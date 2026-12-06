package zemberek.training.disambiguation;

import com.beust.jcommander.JCommander;
import com.beust.jcommander.Parameter;
import com.beust.jcommander.ParameterException;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import zemberek.core.logging.Log;
import zemberek.core.text.TextUtil;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.analysis.AnalysisCache;
import zemberek.morphology.analysis.SingleAnalysis;
import zemberek.morphology.lexicon.RootLexicon;
import zemberek.tokenization.Token;
import zemberek.tokenization.TurkishTokenizer;

/**
 * Stage 3: Multi-threaded candidate parse JSONL exporter for selected slices.
 *
 * <p>Emits only the minimal fields required by {@code annotate_slices_batch.py}:
 * {@code sentence_id}, {@code text}, and {@code tokens[]} with {@code index}, {@code surface},
 * {@code is_ambiguous} (true iff {@code unique formatLong() > 1}), {@code selected_candidate_id},
 * and {@code candidates[{id, zemberek_key}]}.
 */
public class SliceCandidateGenerator {

  @Parameter(names = {"--slicesDir", "-i"}, required = true,
      description = "Input root directory containing test_slices/ and train_slices/.")
  public Path slicesDir;

  @Parameter(names = {"--outputDir", "-o"}, required = true,
      description = "Output root directory for generated *_candidates.jsonl files.")
  public Path outputDir;

  @Parameter(names = {"--pool", "-p"},
      description = "Slice pool to export: 'all', 'test', or 'train' (default: all).")
  public String pool = "all";

  @Parameter(names = {"--maxSlices", "-m"},
      description = "Maximum slices per pool to export (-1 = all).")
  public int maxSlices = -1;

  @Parameter(names = {"--threads", "-t"}, description = "Number of worker threads.")
  public int threads = 16;

  @Parameter(names = {"-h", "--help"}, help = true, description = "Show usage.")
  public boolean help;

  private record SliceJob(String sliceName, Path txtPath, Path outJsonl) {}

  private record ExportStats(int sentences, int tokens, int ambigTokens) {}

  private record CandidateRecord(int id, String zemberek_key) {}

  private record TokenRecord(
      int index,
      String surface,
      boolean is_ambiguous,
      Integer selected_candidate_id,
      List<CandidateRecord> candidates) {}

  private record SentenceRecord(String sentence_id, String text, List<TokenRecord> tokens) {}

  public static void main(String[] args) throws Exception {
    SliceCandidateGenerator app = new SliceCandidateGenerator();
    JCommander jc =
        JCommander.newBuilder().addObject(app).programName("SliceCandidateGenerator").build();
    try {
      jc.parse(args);
    } catch (ParameterException e) {
      System.err.println(e.getMessage());
      jc.usage();
      System.exit(1);
    }
    if (app.help) {
      jc.usage();
      return;
    }
    app.run();
  }

  public void run() throws Exception {
    long t0 = System.currentTimeMillis();
    if (!Files.isDirectory(slicesDir)) {
      throw new IllegalArgumentException("Slices directory not found: " + slicesDir);
    }

    List<SliceJob> jobs = new ArrayList<>();
    if ("all".equalsIgnoreCase(pool) || "test".equalsIgnoreCase(pool)) {
      jobs.addAll(discoverJobs(slicesDir.resolve("test_slices"), outputDir.resolve("test/candidates")));
    }
    if ("all".equalsIgnoreCase(pool) || "train".equalsIgnoreCase(pool)) {
      jobs.addAll(discoverJobs(slicesDir.resolve("train_slices"), outputDir.resolve("train/candidates")));
    }
    if (jobs.isEmpty()) {
      Log.warn("No slice .txt files found under %s (pool=%s).", slicesDir, pool);
      return;
    }

    RootLexicon lexicon = RootLexicon.getDefault();
    AnalysisCache cache = AnalysisCache.builder().dynamicCacheSize(50_000, 500_000).build();
    TurkishTokenizer tokenizer = TurkishTokenizer.DEFAULT;
    ThreadLocal<TurkishMorphology> threadMorph = ThreadLocal.withInitial(() ->
        TurkishMorphology.builder().setLexicon(lexicon).setCache(cache).setTokenizer(tokenizer).build());

    int workers = Math.min(Math.max(1, threads), jobs.size());
    ExecutorService exec = Executors.newFixedThreadPool(workers);
    int totalSents = 0, totalToks = 0, totalAmbig = 0;
    try {
      List<Future<ExportStats>> futures = new ArrayList<>(jobs.size());
      for (SliceJob job : jobs) {
        futures.add(exec.submit(() -> exportSlice(job, tokenizer, threadMorph.get())));
      }
      for (Future<ExportStats> f : futures) {
        ExportStats st = f.get();
        totalSents += st.sentences;
        totalToks += st.tokens;
        totalAmbig += st.ambigTokens;
      }
    } finally {
      exec.shutdown();
    }

    Log.info("Exported %d slice(s) (%,d sentences, %,d tokens, %,d ambiguous) in %.2f s.",
        jobs.size(), totalSents, totalToks, totalAmbig, (System.currentTimeMillis() - t0) / 1000.0);
  }

  private List<SliceJob> discoverJobs(Path inDir, Path outDir) throws IOException {
    if (!Files.isDirectory(inDir)) {
      return List.of();
    }
    Files.createDirectories(outDir);
    try (Stream<Path> s = Files.list(inDir)) {
      Stream<Path> files = s
          .filter(Files::isRegularFile)
          .filter(p -> p.getFileName().toString().endsWith(".txt"))
          .sorted(Comparator.comparing(p -> p.getFileName().toString()));
      if (maxSlices > 0) {
        files = files.limit(maxSlices);
      }
      return files.map(p -> {
        String fname = p.getFileName().toString();
        String sliceName = fname.substring(0, fname.length() - 4);
        return new SliceJob(sliceName, p, outDir.resolve(sliceName + "_candidates.jsonl"));
      }).toList();
    }
  }

  private static ExportStats exportSlice(
      SliceJob job, TurkishTokenizer tokenizer, TurkishMorphology morph) throws IOException {
    Gson gson = new GsonBuilder().disableHtmlEscaping().create();
    int sents = 0, toks = 0, ambig = 0;

    try (BufferedReader br = Files.newBufferedReader(job.txtPath, StandardCharsets.UTF_8);
         BufferedWriter bw = Files.newBufferedWriter(job.outJsonl, StandardCharsets.UTF_8)) {
      String raw;
      while ((raw = br.readLine()) != null) {
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
          continue;
        }
        sents++;
        String normalized = TextUtil.normalizeQuotesHyphens(trimmed);
        List<Token> rawTokens = tokenizer.tokenize(normalized);
        List<TokenRecord> tokenRecords = new ArrayList<>(rawTokens.size());

        for (int i = 0; i < rawTokens.size(); i++) {
          Token token = rawTokens.get(i);
          List<SingleAnalysis> results = morph.analyze(token).getAnalysisResults();
          List<CandidateRecord> cands = new ArrayList<>(results.size());
          Set<String> uniqueKeys = new HashSet<>(results.size() * 2);
          for (int cId = 0; cId < results.size(); cId++) {
            String key = results.get(cId).formatLong();
            uniqueKeys.add(key);
            cands.add(new CandidateRecord(cId, key));
          }
          boolean isAmbig = uniqueKeys.size() > 1;
          if (isAmbig) {
            ambig++;
          }
          tokenRecords.add(new TokenRecord(i, token.getText(), isAmbig, isAmbig ? null : 0, cands));
        }
        toks += tokenRecords.size();
        String sid = String.format(Locale.ROOT, "%s_s%04d", job.sliceName, sents);
        bw.write(gson.toJson(new SentenceRecord(sid, normalized, tokenRecords)));
        bw.newLine();
      }
    }
    return new ExportStats(sents, toks, ambig);
  }
}
