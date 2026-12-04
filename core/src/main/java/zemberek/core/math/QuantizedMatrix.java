package zemberek.core.math;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;

/**
 * Compact 2D weight matrix supporting both full-precision {@code FP32} ({@link #DTYPE_FP32}) and
 * symmetric per-row {@code INT8} quantization ({@link #DTYPE_INT8}: {@code w[r, c] = scales[r] *
 * qData[r * cols + c]}).
 *
 * <p>All hot-path operations are allocation-free and write into caller-provided {@code float[]}
 * scratch buffers. Shared by Zemberek's pure-Java neural modules (such as {@code zemberek-dependency}
 * and {@code zemberek-ner}).
 */
public final class QuantizedMatrix {

  public static final byte DTYPE_FP32 = 0;
  public static final byte DTYPE_INT8 = 1;

  public final int rows;
  public final int cols;
  public final byte dtype;
  public final float[] fData;   // non-null iff dtype == DTYPE_FP32
  public final byte[] qData;    // non-null iff dtype == DTYPE_INT8
  public final float[] scales;  // non-null iff dtype == DTYPE_INT8 (length = rows)

  private QuantizedMatrix(
      int rows, int cols, byte dtype, float[] fData, byte[] qData, float[] scales) {
    this.rows = rows;
    this.cols = cols;
    this.dtype = dtype;
    this.fData = fData;
    this.qData = qData;
    this.scales = scales;
  }

  public static QuantizedMatrix ofFloat(int rows, int cols, float[] data) {
    if (data.length != rows * cols) {
      throw new IllegalArgumentException(
          "Expected " + (rows * cols) + " floats, got " + data.length);
    }
    return new QuantizedMatrix(rows, cols, DTYPE_FP32, data, null, null);
  }

  public static QuantizedMatrix quantizePerRowInt8(int rows, int cols, float[] data) {
    if (data.length != rows * cols) {
      throw new IllegalArgumentException(
          "Expected " + (rows * cols) + " floats, got " + data.length);
    }
    byte[] q = new byte[rows * cols];
    float[] sc = new float[rows];
    for (int r = 0; r < rows; r++) {
      int base = r * cols;
      float maxAbs = 0f;
      for (int c = 0; c < cols; c++) {
        float a = Math.abs(data[base + c]);
        if (a > maxAbs) {
          maxAbs = a;
        }
      }
      if (maxAbs == 0f) {
        sc[r] = 0f;
      } else {
        float scale = maxAbs / 127.0f;
        float invScale = 127.0f / maxAbs;
        sc[r] = scale;
        for (int c = 0; c < cols; c++) {
          int v = Math.round(data[base + c] * invScale);
          if (v > 127) {
            v = 127;
          } else if (v < -127) {
            v = -127;
          }
          q[base + c] = (byte) v;
        }
      }
    }
    return new QuantizedMatrix(rows, cols, DTYPE_INT8, null, q, sc);
  }

  /**
   * Returns a full-precision {@code FP32} view of this matrix (dequantizing INT8 rows once at load
   * time) so hot-path compute layers avoid byte-to-float widening and benefit from pipelined FMA.
   */
  public QuantizedMatrix unpackToFloat() {
    if (dtype == DTYPE_FP32) {
      return this;
    }
    float[] f = new float[rows * cols];
    byte[] q = qData;
    float[] sc = scales;
    for (int r = 0; r < rows; r++) {
      int base = r * cols;
      float s = sc[r];
      for (int c = 0; c < cols; c++) {
        f[base + c] = q[base + c] * s;
      }
    }
    return new QuantizedMatrix(rows, cols, DTYPE_FP32, f, null, null);
  }

  /**
   * Unpacks this matrix into a transposed 0-based {@code float[cols][rows]} compute layout
   * ({@code wCols[c][r] = W[r, c]}) that eliminates loop-carried reduction dependencies and enables
   * HotSpot C2 AVX2/NEON SIMD auto-vectorization in batched matrix-vector products.
   */
  public TransposedFloatMatrix toTransposedFloat() {
    float[][] wCols = new float[cols][rows];
    if (dtype == DTYPE_FP32) {
      float[] f = fData;
      for (int r = 0; r < rows; r++) {
        int base = r * cols;
        for (int c = 0; c < cols; c++) {
          wCols[c][r] = f[base + c];
        }
      }
    } else {
      byte[] q = qData;
      float[] sc = scales;
      for (int r = 0; r < rows; r++) {
        int base = r * cols;
        float s = sc[r];
        for (int c = 0; c < cols; c++) {
          wCols[c][r] = q[base + c] * s;
        }
      }
    }
    return new TransposedFloatMatrix(rows, cols, wCols);
  }

  /**
   * Transposed {@code FP32} compute view ({@code float[cols][rows]}) optimized for HotSpot C2
   * auto-vectorized SAXPY accumulation across 4 tokens simultaneously.
   */
  public static final class TransposedFloatMatrix {
    public final int rows;
    public final int cols;
    private final float[][] wCols;

    TransposedFloatMatrix(int rows, int cols, float[][] wCols) {
      this.rows = rows;
      this.cols = cols;
      this.wCols = wCols;
    }

    private static void saxpy1(float v0, float[] wCol, float[] b0) {
      int n = Math.min(wCol.length, b0.length);
      for (int r = 0; r < n; r++) {
        b0[r] = Math.fma(v0, wCol[r], b0[r]);
      }
    }

    private static void saxpy4(
        float v0,
        float v1,
        float v2,
        float v3,
        float[] wCol,
        float[] b0,
        float[] b1,
        float[] b2,
        float[] b3) {
      int n = Math.min(
          wCol.length,
          Math.min(Math.min(b0.length, b1.length), Math.min(b2.length, b3.length)));
      for (int r = 0; r < n; r++) {
        float w = wCol[r];
        b0[r] = Math.fma(v0, w, b0[r]);
        b1[r] = Math.fma(v1, w, b1[r]);
        b2[r] = Math.fma(v2, w, b2[r]);
        b3[r] = Math.fma(v3, w, b3[r]);
      }
    }

    /**
     * Computes {@code b0[0..rows) = W * x[xOff..xOff+cols) + bias} directly into a 0-based
     * {@code float[rows]} buffer.
     */
    public void matVecAddBiasZeroBased(float[] x, int xOff, float[] bias, float[] b0) {
      System.arraycopy(bias, 0, b0, 0, rows);
      float[][] wc = wCols;
      for (int c = 0; c < cols; c++) {
        float v = x[xOff + c];
        if (v != 0f) {
          saxpy1(v, wc[c], b0);
        }
      }
    }

    /**
     * Batched {@code out[(outStart+k)*rows ..) = W * x[(xStart+k)*cols ..) + bias} across
     * {@code count} vectors using 4-way register-blocked SIMD SAXPY into caller-provided
     * 0-based scratch arrays {@code b0..b3} (each of length {@code >= rows}).
     */
    public void matMulAddBiasBatch(
        float[] x,
        int xStart,
        float[] bias,
        float[] out,
        int outStart,
        int count,
        float[] b0,
        float[] b1,
        float[] b2,
        float[] b3) {
      if (count <= 0) {
        return;
      }
      int rCount = rows;
      int cCount = cols;
      float[][] wc = wCols;
      int k = 0;
      int limit4 = count - 3;
      for (; k < limit4; k += 4) {
        System.arraycopy(bias, 0, b0, 0, rCount);
        System.arraycopy(bias, 0, b1, 0, rCount);
        System.arraycopy(bias, 0, b2, 0, rCount);
        System.arraycopy(bias, 0, b3, 0, rCount);
        int x0 = (xStart + k) * cCount;
        int x1 = x0 + cCount;
        int x2 = x1 + cCount;
        int x3 = x2 + cCount;
        for (int c = 0; c < cCount; c++) {
          float v0 = x[x0 + c];
          float v1 = x[x1 + c];
          float v2 = x[x2 + c];
          float v3 = x[x3 + c];
          if (v0 != 0f || v1 != 0f || v2 != 0f || v3 != 0f) {
            saxpy4(v0, v1, v2, v3, wc[c], b0, b1, b2, b3);
          }
        }
        int o0 = (outStart + k) * rCount;
        System.arraycopy(b0, 0, out, o0, rCount);
        System.arraycopy(b1, 0, out, o0 + rCount, rCount);
        System.arraycopy(b2, 0, out, o0 + 2 * rCount, rCount);
        System.arraycopy(b3, 0, out, o0 + 3 * rCount, rCount);
      }
      for (; k < count; k++) {
        matVecAddBiasZeroBased(x, (xStart + k) * cCount, bias, b0);
        System.arraycopy(b0, 0, out, (outStart + k) * rCount, rCount);
      }
    }

    /**
     * Batched {@code out[(outStart+k)*rows ..) += W * x[(xStart+k)*cols ..)} across {@code count}
     * vectors using 4-way register-blocked SIMD SAXPY into caller-provided 0-based scratch arrays
     * {@code b0..b3} (each of length {@code >= rows}).
     */
    public void matMulAccumulateBatch(
        float[] x,
        int xStart,
        float[] out,
        int outStart,
        int count,
        float[] b0,
        float[] b1,
        float[] b2,
        float[] b3) {
      if (count <= 0) {
        return;
      }
      int rCount = rows;
      int cCount = cols;
      float[][] wc = wCols;
      int k = 0;
      int limit4 = count - 3;
      for (; k < limit4; k += 4) {
        int o0 = (outStart + k) * rCount;
        System.arraycopy(out, o0, b0, 0, rCount);
        System.arraycopy(out, o0 + rCount, b1, 0, rCount);
        System.arraycopy(out, o0 + 2 * rCount, b2, 0, rCount);
        System.arraycopy(out, o0 + 3 * rCount, b3, 0, rCount);
        int x0 = (xStart + k) * cCount;
        int x1 = x0 + cCount;
        int x2 = x1 + cCount;
        int x3 = x2 + cCount;
        for (int c = 0; c < cCount; c++) {
          float v0 = x[x0 + c];
          float v1 = x[x1 + c];
          float v2 = x[x2 + c];
          float v3 = x[x3 + c];
          if (v0 != 0f || v1 != 0f || v2 != 0f || v3 != 0f) {
            saxpy4(v0, v1, v2, v3, wc[c], b0, b1, b2, b3);
          }
        }
        System.arraycopy(b0, 0, out, o0, rCount);
        System.arraycopy(b1, 0, out, o0 + rCount, rCount);
        System.arraycopy(b2, 0, out, o0 + 2 * rCount, rCount);
        System.arraycopy(b3, 0, out, o0 + 3 * rCount, rCount);
      }
      for (; k < count; k++) {
        int o0 = (outStart + k) * rCount;
        System.arraycopy(out, o0, b0, 0, rCount);
        int xOff = (xStart + k) * cCount;
        for (int c = 0; c < cCount; c++) {
          float v = x[xOff + c];
          if (v != 0f) {
            saxpy1(v, wc[c], b0);
          }
        }
        System.arraycopy(b0, 0, out, o0, rCount);
      }
    }

    /**
     * Batched CharCNN strided-window matrix-vector add-bias: for {@code pos = 0 .. numWindows - 1},
     * computes {@code W * seq[pos * stride .. pos * stride + cols) + bias}, applies ReLU, and
     * writes the element-wise maximum across all windows into {@code outMax[outOff .. outOff+rows)}.
     */
    public void charCnnMaxPool(
        float[] seq,
        int stride,
        int numWindows,
        float[] bias,
        float[] outMax,
        int outOff,
        float[] b0,
        float[] b1,
        float[] b2,
        float[] b3) {
      int rCount = rows;
      int cCount = cols;
      float[][] wc = wCols;
      Arrays.fill(outMax, outOff, outOff + rCount, 0f);
      int pos = 0;
      int limit4 = numWindows - 3;
      for (; pos < limit4; pos += 4) {
        System.arraycopy(bias, 0, b0, 0, rCount);
        System.arraycopy(bias, 0, b1, 0, rCount);
        System.arraycopy(bias, 0, b2, 0, rCount);
        System.arraycopy(bias, 0, b3, 0, rCount);
        int x0 = pos * stride;
        int x1 = x0 + stride;
        int x2 = x1 + stride;
        int x3 = x2 + stride;
        for (int c = 0; c < cCount; c++) {
          float v0 = seq[x0 + c];
          float v1 = seq[x1 + c];
          float v2 = seq[x2 + c];
          float v3 = seq[x3 + c];
          if (v0 != 0f || v1 != 0f || v2 != 0f || v3 != 0f) {
            saxpy4(v0, v1, v2, v3, wc[c], b0, b1, b2, b3);
          }
        }
        for (int r = 0; r < rCount; r++) {
          float m = outMax[outOff + r];
          float a = b0[r];
          if (a > m) {
            m = a;
          }
          a = b1[r];
          if (a > m) {
            m = a;
          }
          a = b2[r];
          if (a > m) {
            m = a;
          }
          a = b3[r];
          if (a > m) {
            m = a;
          }
          outMax[outOff + r] = m;
        }
      }
      for (; pos < numWindows; pos++) {
        matVecAddBiasZeroBased(seq, pos * stride, bias, b0);
        for (int r = 0; r < rCount; r++) {
          float a = b0[r];
          if (a > outMax[outOff + r]) {
            outMax[outOff + r] = a;
          }
        }
      }
    }

    /** Reconstructs a row-major {@code FP32} {@link QuantizedMatrix} (for serialization). */
    public QuantizedMatrix toRowMajorFloat() {
      float[] data = new float[rows * cols];
      for (int c = 0; c < cols; c++) {
        float[] col = wCols[c];
        for (int r = 0; r < rows; r++) {
          data[r * cols + c] = col[r];
        }
      }
      return QuantizedMatrix.ofFloat(rows, cols, data);
    }
  }

  /** Copies row {@code r} into {@code out[outOff .. outOff + cols)}. */
  public void rowToFloat(int r, float[] out, int outOff) {
    int base = r * cols;
    if (dtype == DTYPE_FP32) {
      System.arraycopy(fData, base, out, outOff, cols);
    } else {
      float s = scales[r];
      byte[] q = qData;
      for (int c = 0; c < cols; c++) {
        out[outOff + c] = q[base + c] * s;
      }
    }
  }

  /** Adds row {@code r} element-wise into {@code out[outOff .. outOff + cols)}. */
  public void addRowToFloat(int r, float[] out, int outOff) {
    int base = r * cols;
    if (dtype == DTYPE_FP32) {
      float[] f = fData;
      for (int c = 0; c < cols; c++) {
        out[outOff + c] += f[base + c];
      }
    } else {
      float s = scales[r];
      byte[] q = qData;
      for (int c = 0; c < cols; c++) {
        out[outOff + c] += q[base + c] * s;
      }
    }
  }

  /** 4-way unrolled float dot product breaking FP reduction latency chains for HotSpot C2. */
  private static float dot4(float[] a, int aOff, float[] b, int bOff, int len) {
    float s0 = 0f;
    float s1 = 0f;
    float s2 = 0f;
    float s3 = 0f;
    int limit = len - 3;
    int c = 0;
    for (; c < limit; c += 4) {
      s0 = Math.fma(a[aOff + c], b[bOff + c], s0);
      s1 = Math.fma(a[aOff + c + 1], b[bOff + c + 1], s1);
      s2 = Math.fma(a[aOff + c + 2], b[bOff + c + 2], s2);
      s3 = Math.fma(a[aOff + c + 3], b[bOff + c + 3], s3);
    }
    float sum = (s0 + s1) + (s2 + s3);
    for (; c < len; c++) {
      sum = Math.fma(a[aOff + c], b[bOff + c], sum);
    }
    return sum;
  }

  /** Computes {@code out[outOff .. outOff + rows) = W * x[xOff .. xOff + cols)}. */
  public void matVec(float[] x, int xOff, float[] out, int outOff) {
    int rCount = rows;
    int cCount = cols;
    if (dtype == DTYPE_FP32) {
      float[] f = fData;
      for (int r = 0; r < rCount; r++) {
        out[outOff + r] = dot4(f, r * cCount, x, xOff, cCount);
      }
    } else {
      byte[] q = qData;
      float[] sc = scales;
      for (int r = 0; r < rCount; r++) {
        int base = r * cCount;
        float sum = 0f;
        for (int c = 0; c < cCount; c++) {
          sum += q[base + c] * x[xOff + c];
        }
        out[outOff + r] = sum * sc[r];
      }
    }
  }

  /** Computes {@code out[outOff .. outOff + rows) = W * x[xOff .. xOff + cols) + bias}. */
  public void matVecAddBias(float[] x, int xOff, float[] bias, float[] out, int outOff) {
    int rCount = rows;
    int cCount = cols;
    if (dtype == DTYPE_FP32) {
      float[] f = fData;
      for (int r = 0; r < rCount; r++) {
        out[outOff + r] = dot4(f, r * cCount, x, xOff, cCount) + bias[r];
      }
    } else {
      byte[] q = qData;
      float[] sc = scales;
      for (int r = 0; r < rCount; r++) {
        int base = r * cCount;
        float sum = 0f;
        for (int c = 0; c < cCount; c++) {
          sum += q[base + c] * x[xOff + c];
        }
        out[outOff + r] = sum * sc[r] + bias[r];
      }
    }
  }

  /**
   * Accumulates {@code out[outOff .. outOff + rows) += W * x[xOff .. xOff + cols)}.
   */
  public void matVecAccumulate(float[] x, int xOff, float[] out, int outOff) {
    int rCount = rows;
    int cCount = cols;
    if (dtype == DTYPE_FP32) {
      float[] f = fData;
      for (int r = 0; r < rCount; r++) {
        out[outOff + r] += dot4(f, r * cCount, x, xOff, cCount);
      }
    } else {
      byte[] q = qData;
      float[] sc = scales;
      for (int r = 0; r < rCount; r++) {
        int base = r * cCount;
        float sum = 0f;
        for (int c = 0; c < cCount; c++) {
          sum += q[base + c] * x[xOff + c];
        }
        out[outOff + r] += sum * sc[r];
      }
    }
  }

  /**
   * Register-blocked batch accumulation across a sequence of {@code count} vectors:
   * for {@code k = 0 .. count - 1}, accumulates
   * {@code out[(outStart + k) * rows ..) += W * x[(xStart + k) * cols ..)}.
   *
   * <p>Reuses each row of {@code W} across 4 contiguous tokens simultaneously to maximize L1 cache
   * hit rate in non-recurrent layers (e.g. dilated 1D convolutions and token-wise MLPs).
   */
  public void matMulAccumulateBatch(
      float[] x, int xStart, float[] out, int outStart, int count) {
    if (count <= 0) {
      return;
    }
    int rCount = rows;
    int cCount = cols;
    if (dtype != DTYPE_FP32) {
      for (int k = 0; k < count; k++) {
        matVecAccumulate(x, (xStart + k) * cCount, out, (outStart + k) * rCount);
      }
      return;
    }
    float[] f = fData;
    int k = 0;
    int limit4 = count - 3;
    for (; k < limit4; k += 4) {
      int x0 = (xStart + k) * cCount;
      int x1 = x0 + cCount;
      int x2 = x1 + cCount;
      int x3 = x2 + cCount;
      int o0 = (outStart + k) * rCount;
      int o1 = o0 + rCount;
      int o2 = o1 + rCount;
      int o3 = o2 + rCount;
      for (int r = 0; r < rCount; r++) {
        int wBase = r * cCount;
        float a0 = 0f;
        float a1 = 0f;
        float a2 = 0f;
        float a3 = 0f;
        for (int c = 0; c < cCount; c++) {
          float w = f[wBase + c];
          a0 = Math.fma(w, x[x0 + c], a0);
          a1 = Math.fma(w, x[x1 + c], a1);
          a2 = Math.fma(w, x[x2 + c], a2);
          a3 = Math.fma(w, x[x3 + c], a3);
        }
        out[o0 + r] += a0;
        out[o1 + r] += a1;
        out[o2 + r] += a2;
        out[o3 + r] += a3;
      }
    }
    for (; k < count; k++) {
      matVecAccumulate(x, (xStart + k) * cCount, out, (outStart + k) * rCount);
    }
  }

  /** Computes {@code out[outOff .. outOff + cols) = x[xOff .. xOff + rows)^T * W}. */
  public void vecMat(float[] x, int xOff, float[] out, int outOff) {
    int rCount = rows;
    int cCount = cols;
    Arrays.fill(out, outOff, outOff + cCount, 0f);
    if (dtype == DTYPE_FP32) {
      float[] f = fData;
      for (int r = 0; r < rCount; r++) {
        float xr = x[xOff + r];
        if (xr == 0f) {
          continue;
        }
        int base = r * cCount;
        for (int c = 0; c < cCount; c++) {
          out[outOff + c] = Math.fma(xr, f[base + c], out[outOff + c]);
        }
      }
    } else {
      byte[] q = qData;
      float[] sc = scales;
      for (int r = 0; r < rCount; r++) {
        float xr = x[xOff + r] * sc[r];
        if (xr == 0f) {
          continue;
        }
        int base = r * cCount;
        for (int c = 0; c < cCount; c++) {
          out[outOff + c] += xr * q[base + c];
        }
      }
    }
  }

  /** Computes scalar bilinear form {@code u^T * W * v} where {@code u.length == rows, v.length == cols}. */
  public float bilinear(float[] u, float[] v) {
    int rCount = rows;
    int cCount = cols;
    float total = 0f;
    if (dtype == DTYPE_FP32) {
      float[] f = fData;
      for (int r = 0; r < rCount; r++) {
        float ur = u[r];
        if (ur != 0f) {
          total = Math.fma(ur, dot4(f, r * cCount, v, 0, cCount), total);
        }
      }
    } else {
      byte[] q = qData;
      float[] sc = scales;
      for (int r = 0; r < rCount; r++) {
        int base = r * cCount;
        float rowDot = 0f;
        for (int c = 0; c < cCount; c++) {
          rowDot += q[base + c] * v[c];
        }
        total += u[r] * sc[r] * rowDot;
      }
    }
    return total;
  }

  public void write(DataOutputStream out) throws IOException {
    out.writeByte(dtype);
    out.writeInt(rows);
    out.writeInt(cols);
    if (dtype == DTYPE_FP32) {
      for (float v : fData) {
        out.writeFloat(v);
      }
    } else {
      for (float s : scales) {
        out.writeFloat(s);
      }
      out.write(qData);
    }
  }

  public static QuantizedMatrix read(DataInputStream in) throws IOException {
    byte dtype = in.readByte();
    int rows = in.readInt();
    int cols = in.readInt();
    if (rows < 0 || cols < 0) {
      throw new IOException("Negative QuantizedMatrix dimensions: " + rows + "x" + cols);
    }
    final int total;
    try {
      total = Math.multiplyExact(rows, cols);
    } catch (ArithmeticException e) {
      throw new IOException("QuantizedMatrix dimensions overflow: " + rows + "x" + cols, e);
    }
    if (dtype == DTYPE_FP32) {
      float[] f = new float[total];
      for (int i = 0; i < f.length; i++) {
        f[i] = in.readFloat();
      }
      return new QuantizedMatrix(rows, cols, DTYPE_FP32, f, null, null);
    } else if (dtype == DTYPE_INT8) {
      float[] sc = new float[rows];
      for (int i = 0; i < rows; i++) {
        sc[i] = in.readFloat();
      }
      byte[] q = new byte[total];
      in.readFully(q);
      return new QuantizedMatrix(rows, cols, DTYPE_INT8, null, q, sc);
    } else {
      throw new IOException("Unsupported QuantizedMatrix dtype: " + dtype);
    }
  }
}
