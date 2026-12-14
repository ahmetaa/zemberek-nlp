package zemberek.core.hash;

public class IntArrayKeyProvider implements IntHashKeyProvider, HashKeyProvider {

  final int[][] arr;

  public IntArrayKeyProvider(int[][] arr) {
    this.arr = arr;
  }

  public int[] getKey(int index) {
    return arr[index];  //To change body of implemented methods use File | Settings | File Templates.
  }

  public byte[] getKeyAsBytes(int index) {
    int[] k = arr[index];
    byte[] bytes = new byte[k.length * 4];
    int j = 0;
    for (int r : k) {
      bytes[j++] = (byte) (r >> 24);
      bytes[j++] = (byte) (r >> 16);
      bytes[j++] = (byte) (r >> 8);
      bytes[j++] = (byte) r;
    }
    return bytes;  //To change body of implemented methods use File | Settings | File Templates.
  }

  public int keyAmount() {
    return arr.length;
  }
}
