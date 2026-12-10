package zemberek.training.dependency;

import com.beust.jcommander.JCommander;
import com.beust.jcommander.Parameter;
import com.beust.jcommander.ParameterException;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import zemberek.core.logging.Log;
import zemberek.core.text.TextUtil;
import zemberek.core.turkish.Turkish;
import zemberek.dependency.BiaffineDependencyModel;
import zemberek.dependency.BiaffineDependencyModel.ParseDiagnostics;
import zemberek.dependency.BiaffineDependencyModel.TokenDiagnostic;
import zemberek.dependency.TurkishDependencyParser;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.ambiguity.AmbiguityResolver;
import zemberek.morphology.ambiguity.fast.FastPerceptronAmbiguityResolver;
import zemberek.morphology.analysis.AnalysisCache;
import zemberek.morphology.analysis.SentenceAnalysis;
import zemberek.morphology.analysis.format.ConlluFormatter;
import zemberek.morphology.analysis.format.ConlluMwtSpan;
import zemberek.morphology.analysis.format.ConlluSentence;
import zemberek.morphology.analysis.format.ConlluToken;
import zemberek.morphology.lexicon.RootLexicon;
import zemberek.tokenization.TurkishTokenizer;

/**
 * Multi-threaded dependency candidate JSONL exporter for LLM-assisted tree salvage.
 *
 * <p>Pre-parses raw slice {@code .txt} files (via {@link TurkishMorphology} + {@link
 * ConlluFormatter#bounDefault()} + {@link BiaffineDependencyModel#parseWithDiagnostics}) or
 * already-projected CoNLL-U files ({@code --conlluInput}, stripping gold heads/deprels for dev
 * calibration), then filters sentences into the active uncertainty band and hard-phenomenon
 * high-margin stratum.
 */
public class DependencySliceCandidateExporter {

  private static final Set<String> PREDICATE_LEMMAS = Set.of("var", "yok", "değil");

  @Parameter(names = {"--slicesDir", "-i"},
      description = "Input root directory containing test_slices/ and train_slices/.")
  public Path slicesDir;

  @Parameter(names = {"--inputFile"},
      description = "Single raw .txt slice file to export (alternative to --slicesDir).")
  public Path inputFile;

  @Parameter(names = {"--conlluInput"},
      description = "Pre-aligned CoNLL-U file to re-parse without leaking gold heads/deprels.")
  public Path conlluInput;

  @Parameter(names = {"--outputDir", "-o"}, required = true,
      description = "Output root directory for generated *_dep_candidates.jsonl files.")
  public Path outputDir;

  @Parameter(names = {"--pool", "-p"},
      description = "Slice pool to export with --slicesDir: 'all', 'test', or 'train' (default: all).")
  public String pool = "all";

  @Parameter(names = {"--maxSlices", "-m"},
      description = "Maximum slices per pool to export (-1 = all).")
  public int maxSlices = -1;

  @Parameter(names = {"--modelPath"},
      description = "Optional custom ZDEP model (.bin/.bin.gz). Defaults to bundled BOUN model.")
  public Path modelPath;

  @Parameter(names = {"--threads", "-t"}, description = "Number of worker threads.")
  public int threads = 16;

  @Parameter(names = {"--minTokens"}, description = "Minimum syntactic CoNLL-U tokens (inclusive).")
  public int minTokens = 6;

  @Parameter(names = {"--maxTokens"}, description = "Maximum syntactic CoNLL-U tokens (inclusive).")
  public int maxTokens = 16;

  @Parameter(names = {"--minConf"}, description = "Minimum mean joint confidence for uncertain band.")
  public float minConf = 0.48f;

  @Parameter(names = {"--maxConf"}, description = "Maximum mean joint confidence for uncertain band.")
  public float maxConf = 0.88f;

  @Parameter(names = {"--hardMaxConf"},
      description = "Upper mean joint confidence bound for the hard-phenomenon stratum.")
  public float hardMaxConf = 0.93f;

  @Parameter(names = {"--hardStratumRatio"},
      description = "Target share of kept sentences from the high-margin hard-phenomenon stratum.")
  public float hardStratumRatio = 0.15f;

  @Parameter(names = {"--minUncertain"}, description = "Minimum uncertain content tokens in sweet spot.")
  public int minUncertain = 1;

  @Parameter(names = {"--maxUncertain"}, description = "Maximum uncertain content tokens in sweet spot.")
  public int maxUncertain = 3;

  @Parameter(names = {"--marginThreshold"},
      description = "Arc or relation logit margin below which a content token is marked uncertain.")
  public float marginThreshold = 1.35f;

  @Parameter(names = {"--noFilter"},
      description = "Export all non-empty sentences without length/confidence filtering.")
  public boolean noFilter;

  @Parameter(names = {"-h", "--help"}, help = true, description = "Show usage.")
  public boolean help;

  private record SliceJob(String sliceName, Path inPath, Path outJsonl, boolean isConllu) {}

  private record ExportStats(int total, int keptUncertain, int keptHard, int keptAll) {}

  record MwtSpanRecord(int start_id, int end_id, String form, String misc) {}

  record TokenRecord(
      int id,
      String form,
      String lemma,
      String upos,
      String xpos,
      String feats,
      String misc,
      int head,
      String deprel,
      float conf,
      boolean uncertain,
      Integer alt_head,
      String alt_deprel) {}

  record SentenceRecord(
      String sentence_id,
      String text,
      String stratum,
      float mean_joint_conf,
      int uncertain_count,
      List<MwtSpanRecord> mwt_spans,
      List<TokenRecord> tokens) {}

  record EvaluatedSentence(
      int order,
      String sentenceId,
      String text,
      ParseDiagnostics diagnostics,
      float meanJointConf,
      int uncertainCount,
      boolean hardPhenomenon) {}

  public static void main(String[] args) throws Exception {
    DependencySliceCandidateExporter app = new DependencySliceCandidateExporter();
    JCommander jc = JCommander.newBuilder()
        .addObject(app)
        .programName("DependencySliceCandidateExporter")
        .build();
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
    validateParameters();
    List<SliceJob> jobs = resolveJobs();
    if (jobs.isEmpty()) {
      Log.warn("No input files found to export.");
      return;
    }

    BiaffineDependencyModel model = loadModel(modelPath);
    boolean needsMorph = jobs.stream().anyMatch(j -> !j.isConllu);

    ThreadLocal<TurkishMorphology> threadMorph = null;
    if (needsMorph) {
      RootLexicon lexicon = RootLexicon.getDefault();
      AnalysisCache cache = AnalysisCache.builder().dynamicCacheSize(50_000, 500_000).build();
      AmbiguityResolver resolver = FastPerceptronAmbiguityResolver.createDefault();
      TurkishTokenizer tokenizer = TurkishTokenizer.DEFAULT;
      threadMorph = ThreadLocal.withInitial(() -> TurkishMorphology.builder()
          .setLexicon(lexicon)
          .setCache(cache)
          .setTokenizer(tokenizer)
          .setAmbiguityResolver(resolver)
          .build());
    }

    int workers = Math.min(Math.max(1, threads), jobs.size());
    ExecutorService exec = Executors.newFixedThreadPool(workers);
    int total = 0, uncertain = 0, hard = 0, all = 0;
    try {
      ThreadLocal<TurkishMorphology> morphLocal = threadMorph;
      List<Future<ExportStats>> futures = new ArrayList<>(jobs.size());
      for (SliceJob job : jobs) {
        futures.add(exec.submit(() -> exportJob(job, model, morphLocal)));
      }
      for (Future<ExportStats> f : futures) {
        ExportStats st = f.get();
        total += st.total;
        uncertain += st.keptUncertain;
        hard += st.keptHard;
        all += st.keptAll;
      }
    } finally {
      exec.shutdown();
    }

    int kept = uncertain + hard + all;
    Log.info(
        "Exported %d file(s): kept %,d/%,d sentences (uncertain=%,d, hard_high_margin=%,d, unfiltered=%,d) in %.2f s.",
        jobs.size(), kept, total, uncertain, hard, all, (System.currentTimeMillis() - t0) / 1000.0);
  }

  private void validateParameters() {
    if (minTokens < 1 || minTokens > maxTokens) {
      throw new IllegalArgumentException(
          "Require 1 <= minTokens <= maxTokens, got [" + minTokens + ", " + maxTokens + "]");
    }
    if (minConf < 0f || minConf > maxConf || maxConf > hardMaxConf || hardMaxConf > 1f) {
      throw new IllegalArgumentException(
          "Require 0 <= minConf <= maxConf <= hardMaxConf <= 1");
    }
    if (hardStratumRatio < 0f || hardStratumRatio > 1f) {
      throw new IllegalArgumentException(
          "hardStratumRatio must be in [0, 1], got " + hardStratumRatio);
    }
    if (minUncertain < 0 || minUncertain > maxUncertain) {
      throw new IllegalArgumentException(
          "Require 0 <= minUncertain <= maxUncertain, got [" + minUncertain + ", " + maxUncertain + "]");
    }
  }

  private List<SliceJob> resolveJobs() throws IOException {
    int modes = (slicesDir != null ? 1 : 0)
        + (inputFile != null ? 1 : 0)
        + (conlluInput != null ? 1 : 0);
    if (modes != 1) {
      throw new IllegalArgumentException(
          "Specify exactly one of --slicesDir, --inputFile, or --conlluInput.");
    }
    if (inputFile != null || conlluInput != null) {
      boolean isConllu = conlluInput != null;
      Path inPath = isConllu ? conlluInput : inputFile;
      if (!Files.isRegularFile(inPath)) {
        throw new IllegalArgumentException("Input file not found: " + inPath);
      }
      Files.createDirectories(outputDir);
      String stem = stripExtension(inPath.getFileName().toString());
      return List.of(new SliceJob(
          stem, inPath, outputDir.resolve(stem + "_dep_candidates.jsonl"), isConllu));
    }
    if (!Files.isDirectory(slicesDir)) {
      throw new IllegalArgumentException("Slices directory not found: " + slicesDir);
    }
    String p = pool == null ? "" : pool.toLowerCase(Locale.ROOT);
    if (!p.equals("all") && !p.equals("test") && !p.equals("train")) {
      throw new IllegalArgumentException("Invalid --pool (expected all, test, or train): " + pool);
    }
    List<SliceJob> jobs = new ArrayList<>();
    if (p.equals("all") || p.equals("test")) {
      jobs.addAll(discoverSliceJobs(
          slicesDir.resolve("test_slices"), outputDir.resolve("test/candidates")));
    }
    if (p.equals("all") || p.equals("train")) {
      jobs.addAll(discoverSliceJobs(
          slicesDir.resolve("train_slices"), outputDir.resolve("train/candidates")));
    }
    return jobs;
  }

  private List<SliceJob> discoverSliceJobs(Path inDir, Path outDir) throws IOException {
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
        String stem = stripExtension(p.getFileName().toString());
        return new SliceJob(stem, p, outDir.resolve(stem + "_dep_candidates.jsonl"), false);
      }).toList();
    }
  }

  private ExportStats exportJob(
      SliceJob job,
      BiaffineDependencyModel model,
      ThreadLocal<TurkishMorphology> morphLocal) throws IOException {
    List<EvaluatedSentence> evaluated = new ArrayList<>();
    int total = 0;

    if (job.isConllu) {
      for (ConlluSentence sent : ConlluSentence.parseFile(job.inPath)) {
        if (sent.size() == 0) {
          continue;
        }
        total++;
        String sid = (sent.sentId() != null && !sent.sentId().isEmpty())
            ? sent.sentId()
            : String.format(Locale.ROOT, "%s_s%04d", job.sliceName, total);
        String text = sent.text() != null ? sent.text() : String.join(" ", sent.surfaceForms());
        evaluateIfEligible(total, sid, text, sent, model, evaluated);
      }
    } else {
      TurkishMorphology morph = morphLocal.get();
      ConlluFormatter formatter = ConlluFormatter.bounDefault();
      try (BufferedReader br = Files.newBufferedReader(job.inPath, StandardCharsets.UTF_8)) {
        String raw;
        while ((raw = br.readLine()) != null) {
          String trimmed = raw.trim();
          if (trimmed.isEmpty()) {
            continue;
          }
          total++;
          String nfc = Normalizer.isNormalized(trimmed, Normalizer.Form.NFC)
              ? trimmed
              : Normalizer.normalize(trimmed, Normalizer.Form.NFC);
          String normalized = TextUtil.normalizeQuotesHyphens(nfc);
          SentenceAnalysis analysis = morph.analyzeAndDisambiguate(normalized);
          ConlluSentence projected = formatter.projectSentence(analysis);
          if (projected.size() == 0) {
            continue;
          }
          String sid = String.format(Locale.ROOT, "%s_s%04d", job.sliceName, total);
          evaluateIfEligible(total, sid, normalized, projected, model, evaluated);
        }
      }
    }

    List<SentenceRecord> selected = selectRecords(
        evaluated, minConf, maxConf, hardMaxConf, minUncertain, maxUncertain,
        hardStratumRatio, marginThreshold, noFilter);

    Gson gson = new GsonBuilder().disableHtmlEscaping().create();
    int keptUncertain = 0, keptHard = 0, keptAll = 0;
    Path tmpOut = job.outJsonl.resolveSibling(job.outJsonl.getFileName() + ".tmp");
    try (BufferedWriter bw = Files.newBufferedWriter(tmpOut, StandardCharsets.UTF_8)) {
      for (SentenceRecord rec : selected) {
        bw.write(gson.toJson(rec));
        bw.newLine();
        switch (rec.stratum()) {
          case "uncertain" -> keptUncertain++;
          case "hard_high_margin" -> keptHard++;
          default -> keptAll++;
        }
      }
    }
    Files.move(tmpOut, job.outJsonl, StandardCopyOption.REPLACE_EXISTING);
    return new ExportStats(total, keptUncertain, keptHard, keptAll);
  }

  private void evaluateIfEligible(
      int order,
      String sentenceId,
      String text,
      ConlluSentence sent,
      BiaffineDependencyModel model,
      List<EvaluatedSentence> out) {
    if (!noFilter && !passesLengthAndPredicateGate(sent, minTokens, maxTokens)) {
      return;
    }
    ParseDiagnostics diag = model.parseWithDiagnostics(sent);
    out.add(new EvaluatedSentence(
        order, sentenceId, text, diag,
        diag.meanJointConf(), diag.uncertainContentCount(marginThreshold),
        hasHardPhenomenon(sent)));
  }

  static boolean passesLengthAndPredicateGate(ConlluSentence sent, int minTokens, int maxTokens) {
    int n = sent.size();
    if (n < minTokens || n > maxTokens) {
      return false;
    }
    for (ConlluToken t : sent.tokens()) {
      String upos = t.upos();
      if ("VERB".equals(upos) || "AUX".equals(upos)) {
        return true;
      }
      if (PREDICATE_LEMMAS.contains(t.lemma().toLowerCase(Turkish.LOCALE))) {
        return true;
      }
    }
    return false;
  }

  static boolean hasHardPhenomenon(ConlluSentence sent) {
    if (!sent.mwtSpans().isEmpty()) {
      return true;
    }
    for (ConlluToken t : sent.tokens()) {
      String upos = t.upos();
      if ("ADP".equals(upos)) {
        return true;
      }
      if ("PROPN".equals(upos)
          && (t.form().indexOf('\'') >= 0 || t.form().indexOf('\u2019') >= 0)) {
        return true;
      }
      if ("NOUN".equals(upos)
          && (t.feats().contains("Case=Acc") || t.feats().contains("Person[psor]=3"))) {
        return true;
      }
    }
    return false;
  }

  static List<SentenceRecord> selectRecords(
      List<EvaluatedSentence> evaluated,
      float minConf,
      float maxConf,
      float hardMaxConf,
      int minUncertain,
      int maxUncertain,
      float hardStratumRatio,
      float marginThreshold,
      boolean noFilter) {
    if (noFilter) {
      List<SentenceRecord> out = new ArrayList<>(evaluated.size());
      for (EvaluatedSentence e : evaluated) {
        out.add(toSentenceRecord(e, "all", marginThreshold));
      }
      return out;
    }

    List<EvaluatedSentence> uncertainPool = new ArrayList<>();
    List<EvaluatedSentence> hardPool = new ArrayList<>();
    for (EvaluatedSentence e : evaluated) {
      if (e.meanJointConf >= minConf && e.meanJointConf <= maxConf
          && e.uncertainCount >= minUncertain && e.uncertainCount <= maxUncertain) {
        uncertainPool.add(e);
      } else if (e.meanJointConf > maxConf && e.meanJointConf <= hardMaxConf
          && e.uncertainCount <= maxUncertain && e.hardPhenomenon) {
        hardPool.add(e);
      }
    }

    int maxHard = 0;
    if (!hardPool.isEmpty() && hardStratumRatio > 0f) {
      if (hardStratumRatio >= 1f) {
        maxHard = hardPool.size();
      } else if (!uncertainPool.isEmpty()) {
        maxHard = (int) Math.floor(
            uncertainPool.size() * (hardStratumRatio / (1.0 - hardStratumRatio)));
      }
    }

    int hardLimit = Math.min(maxHard, hardPool.size());
    List<EvaluatedSentence> chosen = new ArrayList<>(uncertainPool.size() + hardLimit);
    chosen.addAll(uncertainPool);
    for (int i = 0; i < hardLimit; i++) {
      chosen.add(hardPool.get((int) ((long) i * hardPool.size() / hardLimit)));
    }
    chosen.sort(Comparator.comparingInt(EvaluatedSentence::order));

    List<SentenceRecord> result = new ArrayList<>(chosen.size());
    for (EvaluatedSentence e : chosen) {
      String stratum = e.meanJointConf <= maxConf ? "uncertain" : "hard_high_margin";
      result.add(toSentenceRecord(e, stratum, marginThreshold));
    }
    return result;
  }

  static SentenceRecord toSentenceRecord(
      EvaluatedSentence e, String stratum, float marginThreshold) {
    ConlluSentence parsed = e.diagnostics.tree().getConlluSentence();
    List<MwtSpanRecord> spans = new ArrayList<>(parsed.mwtSpans().size());
    for (ConlluMwtSpan s : parsed.mwtSpans()) {
      spans.add(new MwtSpanRecord(s.startId(), s.endId(), s.form(), s.misc()));
    }

    List<ConlluToken> conlluTokens = parsed.tokens();
    List<TokenDiagnostic> tds = e.diagnostics.tokenDiagnostics();
    List<TokenRecord> tokens = new ArrayList<>(conlluTokens.size());
    for (int i = 0; i < conlluTokens.size(); i++) {
      ConlluToken ct = conlluTokens.get(i);
      TokenDiagnostic td = tds.get(i);
      boolean uncertain = !"PUNCT".equals(ct.upos()) && td.isUncertain(marginThreshold);
      Integer altHead = null;
      String altDeprel = null;
      if (uncertain) {
        if (td.relMargin() < td.arcMargin() && td.altDeprel() != null) {
          altHead = td.head();
          altDeprel = td.altDeprel();
        } else if (td.altHead() >= 0 && td.altHeadDeprel() != null) {
          altHead = td.altHead();
          altDeprel = td.altHeadDeprel();
        }
      }
      tokens.add(new TokenRecord(
          ct.id(),
          ct.form(),
          ct.lemma(),
          ct.upos(),
          ct.xpos(),
          ct.feats(),
          ct.misc(),
          td.head(),
          td.deprel(),
          round4(td.jointConf()),
          uncertain,
          altHead,
          altDeprel));
    }
    return new SentenceRecord(
        e.sentenceId,
        e.text,
        stratum,
        round4(e.meanJointConf),
        e.uncertainCount,
        spans,
        tokens);
  }

  private static float round4(float v) {
    return Math.round(v * 10_000f) / 10_000f;
  }

  private static String stripExtension(String filename) {
    int dot = filename.lastIndexOf('.');
    return dot > 0 ? filename.substring(0, dot) : filename;
  }

  private static BiaffineDependencyModel loadModel(Path customModelPath) throws IOException {
    if (customModelPath != null) {
      return BiaffineDependencyModel.load(customModelPath);
    }
    InputStream is = TurkishDependencyParser.class.getResourceAsStream(
        TurkishDependencyParser.DEFAULT_MODEL_RESOURCE);
    if (is == null) {
      throw new IOException(
          "Bundled dependency model not found: " + TurkishDependencyParser.DEFAULT_MODEL_RESOURCE);
    }
    try (InputStream closeable = is) {
      return BiaffineDependencyModel.load(closeable);
    }
  }
}
