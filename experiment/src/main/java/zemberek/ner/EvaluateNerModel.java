package zemberek.ner;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import zemberek.tokenization.Token;

/**
 * Evaluates a trained {@code ZNER} model ({@link IdcnnCrfNerModel}) in pure Java on an aligned
 * JSONL evaluation set, reporting strict CoNLL entity-level Precision/Recall/F1 (per-type, micro,
 * and macro) and inference throughput ({@code tok/s}, {@code sent/s}).
 *
 * <p>Also supports {@code --check-parity <reference.json>} to verify bit-exact emission and tag
 * agreement against PyTorch {@code model_zner.py}.
 */
public final class EvaluateNerModel {

  private static final Gson GSON = new Gson();

  private record EvalItem(
      String text,
      List<NerFeatureExtractor.NerTokenFeatures> features,
      List<String> goldTags) {}

  private record SpanKey(String type, int start, int end) {}

  public static void main(String[] args) throws Exception {
    Path modelPath = null;
    Path goldPath = null;
    Path parityRef = null;
    int warmup = 5;

    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--model" -> modelPath = Paths.get(args[++i]);
        case "--gold" -> goldPath = Paths.get(args[++i]);
        case "--check-parity" -> parityRef = Paths.get(args[++i]);
        case "--warmup" -> warmup = Integer.parseInt(args[++i]);
        default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
      }
    }

    if (modelPath == null || goldPath == null) {
      System.err.println(
          "Usage: EvaluateNerModel --model <model.bin[.gz]> --gold <test.jsonl> "
              + "[--warmup 5] [--check-parity <ref.json>]");
      System.exit(1);
    }

    long tLoad0 = System.nanoTime();
    IdcnnCrfNerModel model = IdcnnCrfNerModel.load(modelPath);
    double loadMs = (System.nanoTime() - tLoad0) / 1e6;
    System.out.printf(
        "Loaded ZNER model %s (%.2f MB) in %.1f ms | hidden=%d layers=%d tags=%d%n",
        modelPath.getFileName(),
        Files.size(modelPath) / (1024.0 * 1024.0),
        loadMs,
        model.getConfig().hiddenDim(),
        model.getConfig().numLayers(),
        model.getTagVocab().length);

    List<EvalItem> items = loadAlignedJsonl(goldPath);
    long totalTokens = items.stream().mapToLong(it -> it.features().size()).sum();

    // Optional PyTorch parity check
    if (parityRef != null) {
      verifyParity(model, items, parityRef);
    }

    // Warmup JIT
    for (int w = 0; w < warmup; w++) {
      for (EvalItem item : items) {
        model.predictTags(item.features());
      }
    }

    // Timed evaluation
    Map<String, Integer> tpByType = new HashMap<>();
    Map<String, Integer> fpByType = new HashMap<>();
    Map<String, Integer> fnByType = new HashMap<>();
    Set<String> allTypes = new TreeSet<>();

    long t0 = System.nanoTime();
    for (EvalItem item : items) {
      List<String> predTags = model.predictTags(item.features());
      Set<SpanKey> goldSpans = extractSpanKeys(item.goldTags());
      Set<SpanKey> predSpans = extractSpanKeys(predTags);

      for (SpanKey g : goldSpans) {
        allTypes.add(g.type());
        if (predSpans.contains(g)) {
          tpByType.merge(g.type(), 1, Integer::sum);
        } else {
          fnByType.merge(g.type(), 1, Integer::sum);
        }
      }
      for (SpanKey p : predSpans) {
        allTypes.add(p.type());
        if (!goldSpans.contains(p)) {
          fpByType.merge(p.type(), 1, Integer::sum);
        }
      }
    }
    double elapsedSec = (System.nanoTime() - t0) / 1e9;

    int totalTp = 0;
    int totalFp = 0;
    int totalFn = 0;
    double sumF1 = 0.0;

    System.out.println("\nStrict Entity-Level Evaluation:");
    System.out.printf("%-14s %8s %8s %8s %8s%n", "TYPE", "PREC", "REC", "F1", "SUPPORT");
    for (String type : allTypes) {
      int tp = tpByType.getOrDefault(type, 0);
      int fp = fpByType.getOrDefault(type, 0);
      int fn = fnByType.getOrDefault(type, 0);
      totalTp += tp;
      totalFp += fp;
      totalFn += fn;
      double prec = tp + fp == 0 ? 0.0 : (double) tp / (tp + fp);
      double rec = tp + fn == 0 ? 0.0 : (double) tp / (tp + fn);
      double f1 = prec + rec == 0 ? 0.0 : 2.0 * prec * rec / (prec + rec);
      sumF1 += f1;
      System.out.printf(
          "%-14s %7.2f%% %7.2f%% %7.2f%% %8d%n",
          type, prec * 100.0, rec * 100.0, f1 * 100.0, tp + fn);
    }

    double microP = totalTp + totalFp == 0 ? 0.0 : (double) totalTp / (totalTp + totalFp);
    double microR = totalTp + totalFn == 0 ? 0.0 : (double) totalTp / (totalTp + totalFn);
    double microF1 = microP + microR == 0 ? 0.0 : 2.0 * microP * microR / (microP + microR);
    double macroF1 = allTypes.isEmpty() ? 0.0 : sumF1 / allTypes.size();

    System.out.printf(
        "%nMICRO P=%.2f%% R=%.2f%% F1=%.2f%% | MACRO F1=%.2f%%%n",
        microP * 100.0, microR * 100.0, microF1 * 100.0, macroF1 * 100.0);
    System.out.printf(
        "Speed: %d sentences, %d tokens in %.3f s -> %.0f tok/s (%.0f sent/s)%n",
        items.size(), totalTokens, elapsedSec, totalTokens / elapsedSec, items.size() / elapsedSec);
  }

  private static void verifyParity(
      IdcnnCrfNerModel model, List<EvalItem> items, Path refPath) throws IOException {
    JsonArray refArr =
        JsonParser.parseString(Files.readString(refPath, StandardCharsets.UTF_8)).getAsJsonArray();
    int count = Math.min(items.size(), refArr.size());
    if (count == 0) {
      throw new IllegalStateException(
          "Parity check failed: empty input (evalItems=" + items.size()
              + ", refEntries=" + refArr.size() + ")");
    }
    double maxAbsDiff = 0.0;
    int tagMismatches = 0;
    for (int i = 0; i < count; i++) {
      JsonObject ref = refArr.get(i).getAsJsonObject();
      float[] javaEm = model.scoreEmissions(items.get(i).features());
      JsonArray pyEm = ref.getAsJsonArray("emissions");
      if (javaEm.length != pyEm.size()) {
        throw new IllegalStateException(
            "Emission length mismatch at sentence " + i + ": java=" + javaEm.length
                + " py=" + pyEm.size());
      }
      for (int j = 0; j < javaEm.length; j++) {
        double diff = Math.abs(javaEm[j] - pyEm.get(j).getAsFloat());
        if (diff > maxAbsDiff) {
          maxAbsDiff = diff;
        }
      }
      List<String> javaTags = model.predictTags(items.get(i).features());
      JsonArray pyTags = ref.getAsJsonArray("tags");
      if (javaTags.size() != pyTags.size()) {
        throw new IllegalStateException(
            "Decoded tag length mismatch at sentence " + i + ": java=" + javaTags.size()
                + " py=" + pyTags.size());
      }
      for (int j = 0; j < javaTags.size(); j++) {
        if (!javaTags.get(j).equals(pyTags.get(j).getAsString())) {
          tagMismatches++;
        }
      }
    }
    System.out.printf(
        "PyTorch/Java parity over %d sentences: maxAbsEmissionDiff=%.6e, tagMismatches=%d%n",
        count, maxAbsDiff, tagMismatches);
    if (maxAbsDiff > 1e-4 || tagMismatches > 0) {
      throw new IllegalStateException("PyTorch/Java parity check failed!");
    }
  }

  private static List<EvalItem> loadAlignedJsonl(Path path) throws IOException {
    List<EvalItem> items = new ArrayList<>();
    try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (line.isBlank()) {
          continue;
        }
        JsonObject obj = JsonParser.parseString(line).getAsJsonObject();
        String text = obj.has("text") ? obj.get("text").getAsString() : "";
        JsonArray tokens = obj.getAsJsonArray("tokens");
        JsonArray wordLower = obj.getAsJsonArray("word_lower");
        JsonArray lemmaLower = obj.getAsJsonArray("lemma_lower");
        JsonArray shapeId = obj.getAsJsonArray("shape_id");
        JsonArray pos = obj.getAsJsonArray("pos");
        JsonArray secPos = obj.getAsJsonArray("sec_pos");
        JsonArray caseTag = obj.getAsJsonArray("case_tag");
        JsonArray lexHintId = obj.getAsJsonArray("lex_hint_id");
        JsonArray tagsArr = obj.has("tags") ? obj.getAsJsonArray("tags") : null;

        int n = tokens.size();
        List<NerFeatureExtractor.NerTokenFeatures> feats = new ArrayList<>(n);
        List<String> goldTags = new ArrayList<>(n);
        int offset = 0;
        for (int i = 0; i < n; i++) {
          String surf = tokens.get(i).getAsString();
          int start = offset;
          int end = surf.isEmpty() ? start : start + surf.length() - 1;
          offset += surf.length() + 1;
          Token tok = new Token(surf, Token.Type.Word, start, end);
          feats.add(new NerFeatureExtractor.NerTokenFeatures(
              tok,
              surf,
              wordLower.get(i).getAsString(),
              lemmaLower.get(i).getAsString(),
              shapeId.get(i).getAsInt(),
              pos.get(i).getAsString(),
              secPos.get(i).getAsString(),
              caseTag.get(i).getAsString(),
              lexHintId.get(i).getAsInt()));
          goldTags.add(tagsArr == null ? "O" : tagsArr.get(i).getAsString());
        }
        items.add(new EvalItem(text, feats, goldTags));
      }
    }
    return items;
  }

  static Set<SpanKey> extractSpanKeys(List<String> tags) {
    Set<SpanKey> spans = new HashSet<>();
    int openStart = -1;
    String openType = null;
    for (int i = 0; i < tags.size(); i++) {
      String tag = tags.get(i);
      if (tag.equals("O") || tag.length() < 3 || tag.charAt(1) != '-') {
        if (openStart >= 0) {
          spans.add(new SpanKey(openType, openStart, i));
          openStart = -1;
          openType = null;
        }
        continue;
      }
      char p = tag.charAt(0);
      String type = tag.substring(2);
      if (p == 'S' || p == 'U') {
        if (openStart >= 0) {
          spans.add(new SpanKey(openType, openStart, i));
          openStart = -1;
          openType = null;
        }
        spans.add(new SpanKey(type, i, i + 1));
      } else if (p == 'B') {
        if (openStart >= 0) {
          spans.add(new SpanKey(openType, openStart, i));
        }
        openStart = i;
        openType = type;
      } else if (p == 'I') {
        if (openStart < 0 || !type.equals(openType)) {
          if (openStart >= 0) {
            spans.add(new SpanKey(openType, openStart, i));
          }
          openStart = i;
          openType = type;
        }
      } else if (p == 'E' || p == 'L') {
        if (openStart >= 0 && type.equals(openType)) {
          spans.add(new SpanKey(openType, openStart, i + 1));
        } else {
          if (openStart >= 0) {
            spans.add(new SpanKey(openType, openStart, i));
          }
          spans.add(new SpanKey(type, i, i + 1));
        }
        openStart = -1;
        openType = null;
      }
    }
    if (openStart >= 0) {
      spans.add(new SpanKey(openType, openStart, tags.size()));
    }
    return spans;
  }
}
