package zemberek.apps.demo;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.stream.Collectors;
import zemberek.core.turkish.PrimaryPos;
import zemberek.dependency.DependencyNode;
import zemberek.dependency.DependencyTree;
import zemberek.dependency.TurkishDependencyParser;
import zemberek.lm.compression.SmoothLm;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.analysis.AnalysisFormatter;
import zemberek.morphology.analysis.AnalysisFormatters;
import zemberek.morphology.analysis.SentenceAnalysis;
import zemberek.morphology.analysis.SentenceWordAnalysis;
import zemberek.morphology.analysis.SingleAnalysis;
import zemberek.morphology.analysis.format.ApertiumFormatter;
import zemberek.morphology.analysis.format.ConlluFormatter;
import zemberek.morphology.analysis.format.ConlluMwtSpan;
import zemberek.morphology.analysis.format.OflazerFormatter;
import zemberek.ner.EntityRecognitionResult;
import zemberek.ner.EntitySpan;
import zemberek.ner.TurkishNer;
import zemberek.normalization.v2.SpanLatticePerceptronNormalizer;
import zemberek.tokenization.Token;
import zemberek.tokenization.TurkishSentenceExtractor;
import zemberek.tokenization.TurkishTokenizer;

/**
 * Local interactive HTTP server ({@code jdk.httpserver} + {@code Gson}) for Zemberek NLP:
 * <ul>
 *   <li><b>Normalization</b>: {@link SpanLatticePerceptronNormalizer} ({@code v2.4}) with
 *       interactive multi-span lattice inspection.
 *   <li><b>Deasciifiers</b>: {@code LatticeDeasciifier} vs. classic {@code Deasciifier}.
 *   <li><b>Morphology &amp; Disambiguation</b>: {@link TurkishMorphology#analyzeAndDisambiguate}.
 *   <li><b>Dependency Parsing</b>: {@link TurkishDependencyParser} Universal Dependencies v2 trees.
 *   <li><b>Named Entity Recognition</b>: {@link TurkishNer} hybrid neural IDCNN-CRF + structured
 *       entities.
 *   <li><b>Tokenization &amp; Sentence Boundary Extraction</b>: {@link TurkishTokenizer} and
 *       {@link TurkishSentenceExtractor}.
 * </ul>
 */
public final class ZemberekDemoServer {

  public static final int DEFAULT_PORT = 8080;
  public static final String DEFAULT_HOST = "127.0.0.1";

  private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

  private static final List<Path> DEV_STATIC_DIRS =
      List.of(
          Paths.get("apps/src/main/resources/webdemo"),
          Paths.get("src/main/resources/webdemo"));

  private final TurkishMorphology morphology;
  private final NormalizationInspector normInspector;
  private final DeasciifierInspector deasciifierInspector;
  private final TurkishDependencyParser dependencyParser;
  private final TurkishNer ner;
  private final boolean hasPerceptron;
  private final Object engineLock = new Object();

  public ZemberekDemoServer(
      TurkishMorphology morphology, SpanLatticePerceptronNormalizer perceptron) {
    this(
        morphology,
        perceptron,
        tryLoadDefaultDependencyParser(morphology),
        tryLoadDefaultNer(morphology));
  }

  public ZemberekDemoServer(
      TurkishMorphology morphology,
      SpanLatticePerceptronNormalizer perceptron,
      TurkishDependencyParser dependencyParser) {
    this(morphology, perceptron, dependencyParser, tryLoadDefaultNer(morphology));
  }

  public ZemberekDemoServer(
      TurkishMorphology morphology,
      SpanLatticePerceptronNormalizer perceptron,
      TurkishDependencyParser dependencyParser,
      TurkishNer ner) {
    this.morphology = morphology;
    this.normInspector = new NormalizationInspector(perceptron);
    this.deasciifierInspector = new DeasciifierInspector(morphology);
    this.dependencyParser = dependencyParser;
    this.ner = ner;
    this.hasPerceptron = perceptron != null;
  }

  private static TurkishDependencyParser tryLoadDefaultDependencyParser(
      TurkishMorphology morphology) {
    try {
      return TurkishDependencyParser.createWithDefaults(morphology);
    } catch (IOException e) {
      return null;
    }
  }

  private static TurkishNer tryLoadDefaultNer(TurkishMorphology morphology) {
    try {
      return TurkishNer.createWithDefaults(morphology);
    } catch (IOException e) {
      return TurkishNer.structuredOnly(morphology);
    }
  }

  public record MorphFormatMeta(String id, String label, String description) {}

  public record ServerInfoResponse(
      String version,
      boolean hasZemberekHead,
      List<DeasciifierInspector.DeasciifierEngineMeta> deasciifiers,
      List<MorphFormatMeta> morphFormats) {}

  public record MorphFormatValueDto(
      String id, String label, String best, List<String> alts) {}

  public record MorphWordDto(
      String surface,
      String lemma,
      String bestPos,
      boolean unknown,
      int parseCount,
      String bestFormatted,
      List<String> altParses,
      List<MorphFormatValueDto> formats) {}

  public record MorphExportDto(String id, String label, String hint, String content) {}

  public record MorphResponse(
      double latencyMs,
      int sentenceCount,
      int tokenCount,
      int ambiguousCount,
      List<String> selectedFormats,
      List<MorphWordDto> words,
      List<MorphExportDto> exports) {}

  private record MorphFormatterEntry(MorphFormatMeta meta, AnalysisFormatter formatter) {}

  private static final ConlluFormatter CONLLU_BOUN = ConlluFormatter.bounDefault();
  private static final ConlluFormatter CONLLU_IMST = ConlluFormatter.imstDefault();

  private static final Map<String, MorphFormatterEntry> MORPH_FORMATTERS = buildMorphFormatters();

  private static Map<String, MorphFormatterEntry> buildMorphFormatters() {
    Map<String, MorphFormatterEntry> m = new LinkedHashMap<>();
    addFormat(m, "zemberek", "Zemberek (Default)",
        "Dictionary lemma + surface allomorphs & morpheme IDs with | and → derivation boundaries",
        AnalysisFormatters.DEFAULT);
    addFormat(m, "zemberek_lexical", "Zemberek Lexical",
        "Dictionary lemma + lexical morpheme tags without surface allomorphs",
        AnalysisFormatters.DEFAULT_LEXICAL);
    addFormat(m, "oflazer_metu", "Oflazer (METU-Sabancı)",
        "Strict Oflazer / METU-Sabancı IG format (+Pnon/+Nom, +Pos polarity, ^DB+ splits)",
        AnalysisFormatters.OFLAZER_STRICT);
    addFormat(m, "oflazer_94", "Oflazer (1994)",
        "Classic Oflazer-94 tagset (Adverb label, 3-participle folding, copula IG split)",
        OflazerFormatter.oflazer94());
    addFormat(m, "sak_2008", "Sak (2008)",
        "Haşim Sak disambiguator profile (lowercase roots, flat compound tenses)",
        OflazerFormatter.sak2008());
    addFormat(m, "starlang_upper", "Starlang / KeNet",
        "Uppercase Oflazer tags compatible with KeNet WordNet, Turkish PropBank & FrameNet",
        OflazerFormatter.starlangUpper());
    addFormat(m, "conllu_boun", "CoNLL-U (UD BOUN)",
        "Universal Dependencies v2 (UD_Turkish-BOUN / UD Turkic Harmonized) with MWT splitting",
        CONLLU_BOUN);
    addFormat(m, "conllu_imst", "CoNLL-U (UD IMST)",
        "Universal Dependencies v2 (UD_Turkish-IMST profile) with MWT splitting",
        CONLLU_IMST);
    addFormat(m, "apertium", "Apertium Turkic",
        "Pan-Turkic Apertium tagset & ^surface/analysis$ lexical stream (apertium-tur)",
        ApertiumFormatter.INSTANCE);
    addFormat(m, "unimorph", "UniMorph",
        "SIGMORPHON / unimorph/tur 3-column TSV schema (lemma, surface, feature bundle)",
        AnalysisFormatters.UNIMORPH);
    addFormat(m, "canonical_surface", "Canonical Stem + Suffixes",
        "De-mutated dictionary stem + surface suffix sequence for subword/LLM pre-tokenization",
        AnalysisFormatters.CANONICAL_SURFACE_SEQUENCE);
    addFormat(m, "leipzig", "Leipzig Gloss",
        "Two-tier Leipzig Glossing Rules interlinear segmentation & grammatical gloss",
        AnalysisFormatters.LEIPZIG_INTERLINEAR);
    return Collections.unmodifiableMap(m);
  }

  private static void addFormat(
      Map<String, MorphFormatterEntry> map,
      String id,
      String label,
      String description,
      AnalysisFormatter formatter) {
    map.put(id, new MorphFormatterEntry(new MorphFormatMeta(id, label, description), formatter));
  }

  public static List<MorphFormatMeta> morphFormatMetadata() {
    return MORPH_FORMATTERS.values().stream().map(MorphFormatterEntry::meta).toList();
  }

  public record DependencyNodeDto(
      int id,
      String form,
      String lemma,
      String upos,
      String xpos,
      String feats,
      int headId,
      String deprel,
      String misc) {}

  public record DependencyMwtDto(int startId, int endId, String form) {}

  public record DependencySentenceDto(
      String text,
      List<DependencyNodeDto> nodes,
      List<DependencyMwtDto> mwtSpans,
      String conllu) {}

  public record DependencyResponse(
      double latencyMs,
      int totalTokens,
      List<DependencySentenceDto> sentences,
      String conllu) {}

  public record NerEntityDto(
      String type,
      String text,
      int charStart,
      int charEnd,
      int tokenStart,
      int tokenEnd,
      double confidence,
      boolean structured) {}

  public record NerSentenceDto(String text, int tokenCount, List<NerEntityDto> entities) {}

  public record NerResponse(
      double latencyMs,
      int totalTokens,
      int totalEntities,
      boolean includeStructured,
      List<NerSentenceDto> sentences) {}

  public record TokenDto(String text, String type, int start, int end) {}

  public record TokenizeResponse(
      double latencyMs, List<String> sentences, List<TokenDto> tokens) {}

  private record NormalizeRequest(
      String text, String engine, Boolean inspect, Boolean compareAll) {}

  private record DeasciifyRequest(String text, String engine, Boolean compareAll) {}

  public record MorphRequest(String text, List<String> formats) {}

  private record NerRequest(String text, Boolean includeStructured) {}

  private record TextRequest(String text) {}

  public static ZemberekDemoServer create(Path modelDirOverride, Path zemberekNormRootOverride)
      throws IOException {
    long t0 = System.nanoTime();
    System.out.println("[ZemberekDemoServer] Initializing TurkishMorphology...");
    TurkishMorphology morphology = TurkishMorphology.createWithDefaults();

    SpanLatticePerceptronNormalizer perceptron;
    if (modelDirOverride == null && zemberekNormRootOverride == null) {
      System.out.println(
          "[ZemberekDemoServer] Loading bundled normalization models from Zemberek resources...");
      SmoothLm sharedLm = SpanLatticePerceptronNormalizer.loadDefaultSmoothLm();
      perceptron = SpanLatticePerceptronNormalizer.createWithDefaults(morphology, sharedLm);
    } else {
      SmoothLm lm =
          zemberekNormRootOverride != null
              ? SmoothLm.builder(zemberekNormRootOverride.resolve("lm.2gram.slm"))
                  .logBase(Math.E)
                  .build()
              : SpanLatticePerceptronNormalizer.loadDefaultSmoothLm();
      perceptron =
          modelDirOverride != null
              ? SpanLatticePerceptronNormalizer.load(
                  morphology,
                  lm,
                  Files.exists(modelDirOverride.resolve("knowledge.bin.gz"))
                      ? modelDirOverride.resolve("knowledge.bin.gz")
                      : modelDirOverride.resolve("knowledge.bin"),
                  Files.exists(modelDirOverride.resolve("perceptron.bin.gz"))
                      ? modelDirOverride.resolve("perceptron.bin.gz")
                      : modelDirOverride.resolve("perceptron.bin"))
              : SpanLatticePerceptronNormalizer.createWithDefaults(morphology, lm);
    }

    System.out.println(
        "[ZemberekDemoServer] Loading bundled Turkish UD dependency parser...");
    TurkishDependencyParser dependencyParser =
        TurkishDependencyParser.createWithDefaults(morphology);

    System.out.println(
        "[ZemberekDemoServer] Loading bundled Turkish neural NER model...");
    TurkishNer ner = TurkishNer.createWithDefaults(morphology);

    System.out.printf(
        Locale.US,
        "[ZemberekDemoServer] Models loaded in %.2fs (Perceptron=%.2f MB, %,d sparse features)%n",
        (System.nanoTime() - t0) / 1e9,
        perceptron.modelRamBytes() / (1024.0 * 1024.0),
        perceptron.activeSparseFeatureCount());
    return new ZemberekDemoServer(morphology, perceptron, dependencyParser, ner);
  }

  public HttpServer start(String host, int port) throws IOException {
    warmup();
    HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

    server.createContext("/api/info", this::handleInfo);
    server.createContext(
        "/api/normalize", ex -> handlePost(ex, NormalizeRequest.class, this::runNormalize));
    server.createContext(
        "/api/deasciify", ex -> handlePost(ex, DeasciifyRequest.class, this::runDeasciify));
    server.createContext(
        "/api/morphology", ex -> handlePost(ex, MorphRequest.class, this::runMorphology));
    server.createContext(
        "/api/dependency", ex -> handlePost(ex, TextRequest.class, this::runDependency));
    server.createContext(
        "/api/ner", ex -> handlePost(ex, NerRequest.class, this::runNer));
    server.createContext(
        "/api/tokenize", ex -> handlePost(ex, TextRequest.class, this::runTokenize));
    server.createContext("/", this::handleStatic);

    server.start();
    int boundPort = server.getAddress().getPort();
    System.out.println("========================================================================");
    System.out.printf(
        Locale.US, "  Zemberek NLP Web Demo running at: http://%s:%d/%n", host, boundPort);
    System.out.println(
        "  Active modules : Normalization (v2.4), Deasciifiers, Morphology, Dependency Parsing, Named Entities, Tokenization");
    System.out.println("  Press Ctrl+C to stop.");
    System.out.println("========================================================================");
    return server;
  }

  public static void main(String[] args) {
    StartWebDemo.main(args);
  }

  public void warmup() {
    synchronized (engineLock) {
      if (hasPerceptron) {
        normInspector.normalizeAndInspect(
            "yarın bende gelicem ama saat 7 de orda olurmusun", "perceptron", true, true);
      }
      deasciifierInspector.warmup();
      morphology.analyzeAndDisambiguate("Yarın ben de geleceğim.");
      if (dependencyParser != null) {
        dependencyParser.parse("Yarın ben de geleceğim.");
      }
      if (ner != null) {
        ner.recognize("Prof. Dr. Cahit Arf 15 Ekim 1962'de ODTÜ'de 500 TL burs duyurdu.");
      }
    }
  }

  private void handleInfo(HttpExchange ex) throws IOException {
    if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
      sendJson(ex, 405, Map.of("error", "Method not allowed"));
      return;
    }
    sendJson(
        ex,
        200,
        new ServerInfoResponse(
            "v2.4",
            normInspector.hasZemberekHead(),
            DeasciifierInspector.engineMetadata(),
            morphFormatMetadata()));
  }

  private Object runNormalize(NormalizeRequest req) {
    String text = clampText(req.text(), 20_000);
    String engine = req.engine() == null || req.engine().isBlank() ? "perceptron" : req.engine();
    boolean inspect = req.inspect() == null || req.inspect();
    boolean compareAll = Boolean.TRUE.equals(req.compareAll());
    synchronized (engineLock) {
      return normInspector.normalizeAndInspect(text, engine, inspect, compareAll);
    }
  }

  private Object runDeasciify(DeasciifyRequest req) {
    String text = clampText(req.text(), 20_000);
    String engine = req.engine() == null || req.engine().isBlank() ? "lattice" : req.engine();
    boolean compareAll = req.compareAll() == null || req.compareAll();
    synchronized (engineLock) {
      return deasciifierInspector.deasciifyAndInspect(text, engine, compareAll);
    }
  }

  public MorphResponse runMorphology(MorphRequest req) {
    String text = clampText(req == null ? null : req.text(), 5_000).trim();
    List<MorphFormatterEntry> activeEntries =
        resolveMorphFormatters(req == null ? null : req.formats());
    List<String> selectedIds = activeEntries.stream().map(e -> e.meta().id()).toList();
    if (text.isEmpty()) {
      return new MorphResponse(0.0, 0, 0, 0, selectedIds, List.of(), List.of());
    }

    List<MorphWordDto> words = new ArrayList<>();
    List<SentenceAnalysis> sentenceAnalyses = new ArrayList<>();
    int ambiguousCount = 0;
    long t0 = System.nanoTime();
    synchronized (engineLock) {
      List<String> sents = TurkishSentenceExtractor.DEFAULT.fromParagraph(text);
      if (sents.isEmpty()) {
        sents = List.of(text);
      }
      for (String s : sents) {
        if (s.isBlank()) {
          continue;
        }
        SentenceAnalysis sa = morphology.analyzeAndDisambiguate(s);
        sentenceAnalyses.add(sa);
        for (SentenceWordAnalysis swa : sa.getWordAnalyses()) {
          SingleAnalysis best = swa.getBestAnalysis();
          int parseCount = swa.getWordAnalysis().analysisCount();
          if (parseCount > 1) {
            ambiguousCount++;
          }
          String surface = swa.getWordAnalysis().getInput();
          String lemma = best.isUnknown() ? surface : best.getDictionaryItem().lemma;
          String defaultBest = best.formatLong();
          List<String> defaultAlts = new ArrayList<>();
          for (SingleAnalysis ca : swa.getWordAnalysis()) {
            if (!ca.equals(best)) {
              defaultAlts.add(ca.formatLong());
            }
          }

          List<MorphFormatValueDto> formatValues = new ArrayList<>(activeEntries.size());
          for (MorphFormatterEntry entry : activeEntries) {
            String fmtBest = entry.formatter().format(best);
            Set<String> seenAlts = new LinkedHashSet<>();
            for (SingleAnalysis ca : swa.getWordAnalysis()) {
              if (!ca.equals(best)) {
                String fmtAlt = entry.formatter().format(ca);
                if (!fmtAlt.equals(fmtBest)) {
                  seenAlts.add(fmtAlt);
                }
              }
            }
            formatValues.add(
                new MorphFormatValueDto(
                    entry.meta().id(), entry.meta().label(), fmtBest, List.copyOf(seenAlts)));
          }

          words.add(
              new MorphWordDto(
                  surface,
                  lemma,
                  best.getPos().shortForm,
                  best.isUnknown(),
                  parseCount,
                  defaultBest,
                  defaultAlts,
                  formatValues));
        }
      }
    }

    List<MorphExportDto> exports = buildMorphExports(sentenceAnalyses, activeEntries);
    return new MorphResponse(
        roundMs((System.nanoTime() - t0) / 1e6),
        sentenceAnalyses.size(),
        words.size(),
        ambiguousCount,
        selectedIds,
        words,
        exports);
  }

  private static List<MorphFormatterEntry> resolveMorphFormatters(List<String> requested) {
    if (requested == null || requested.isEmpty()) {
      return List.of(MORPH_FORMATTERS.get("zemberek"));
    }
    List<MorphFormatterEntry> resolved = new ArrayList<>(requested.size());
    Set<String> seen = new LinkedHashSet<>();
    for (String rawId : requested) {
      if (rawId == null) {
        continue;
      }
      String key = rawId.trim().toLowerCase(Locale.ROOT);
      MorphFormatterEntry entry = MORPH_FORMATTERS.get(key);
      if (entry != null && seen.add(key)) {
        resolved.add(entry);
      }
    }
    if (resolved.isEmpty()) {
      return List.of(MORPH_FORMATTERS.get("zemberek"));
    }
    return resolved;
  }

  private static List<MorphExportDto> buildMorphExports(
      List<SentenceAnalysis> sentences, List<MorphFormatterEntry> activeEntries) {
    if (sentences.isEmpty()) {
      return List.of();
    }
    List<MorphExportDto> exports = new ArrayList<>(activeEntries.size());
    for (MorphFormatterEntry entry : activeEntries) {
      AnalysisFormatter fmt = entry.formatter();
      MorphExportDto dto =
          switch (entry.meta().id()) {
            case "conllu_boun" ->
                new MorphExportDto(
                    "conllu_boun",
                    entry.meta().label(),
                    "10-column Universal Dependencies v2 (UD_Turkish-BOUN, autonomous MWT splitting)",
                    CONLLU_BOUN.formatSentences(sentences).trim());
            case "conllu_imst" ->
                new MorphExportDto(
                    "conllu_imst",
                    entry.meta().label(),
                    "10-column Universal Dependencies v2 (UD_Turkish-IMST, autonomous MWT splitting)",
                    CONLLU_IMST.formatSentences(sentences).trim());
            case "apertium" ->
                new MorphExportDto(
                    "apertium",
                    entry.meta().label(),
                    "Apertium lexical stream (^surface/disambiguated$)",
                    sentences.stream()
                        .map(ApertiumFormatter.INSTANCE::formatSentenceStream)
                        .collect(Collectors.joining("\n")));
            case "unimorph" ->
                new MorphExportDto(
                    "unimorph",
                    entry.meta().label(),
                    "3-column SIGMORPHON / unimorph/tur TSV (lemma, surface, feature bundle)",
                    formatUnimorphExport(sentences, fmt));
            case "canonical_surface" ->
                new MorphExportDto(
                    "canonical_surface",
                    entry.meta().label(),
                    "Pre-tokenized sentence lines (canonical stem + surface suffix allomorphs)",
                    sentences.stream()
                        .map(
                            sa ->
                                sa.getWordAnalyses().stream()
                                    .map(w -> fmt.format(w.getBestAnalysis()))
                                    .collect(Collectors.joining(" ")))
                        .collect(Collectors.joining("\n")));
            case "leipzig" ->
                new MorphExportDto(
                    "leipzig",
                    entry.meta().label(),
                    "Aligned two-tier Leipzig Glossing Rules interlinear rows",
                    formatLeipzigExport(sentences, fmt));
            default ->
                new MorphExportDto(
                    entry.meta().id(),
                    entry.meta().label(),
                    "Tab-separated token & disambiguated analysis (surface\\tanalysis)",
                    sentences.stream()
                        .map(
                            sa ->
                                sa.getWordAnalyses().stream()
                                    .map(
                                        w ->
                                            w.getWordAnalysis().getInput()
                                                + '\t'
                                                + fmt.format(w.getBestAnalysis()))
                                    .collect(Collectors.joining("\n")))
                        .collect(Collectors.joining("\n\n")));
          };
      exports.add(dto);
    }
    return exports;
  }

  private static String formatUnimorphExport(
      List<SentenceAnalysis> sentences, AnalysisFormatter fmt) {
    return sentences.stream()
        .map(
            sa -> {
              List<String> rows =
                  sa.getWordAnalyses().stream()
                      .map(SentenceWordAnalysis::getBestAnalysis)
                      .filter(
                          b ->
                              b.isUnknown()
                                  || b.getDictionaryItem().primaryPos != PrimaryPos.Punctuation)
                      .map(fmt::format)
                      .toList();
              if (rows.isEmpty()) {
                rows =
                    sa.getWordAnalyses().stream()
                        .map(w -> fmt.format(w.getBestAnalysis()))
                        .toList();
              }
              return String.join("\n", rows);
            })
        .collect(Collectors.joining("\n\n"));
  }

  private static String formatLeipzigExport(
      List<SentenceAnalysis> sentences, AnalysisFormatter fmt) {
    return sentences.stream()
        .map(
            sa -> {
              StringBuilder surfTier = new StringBuilder();
              StringBuilder glossTier = new StringBuilder();
              List<SentenceWordAnalysis> words = sa.getWordAnalyses();
              for (int i = 0; i < words.size(); i++) {
                String raw = fmt.format(words.get(i).getBestAnalysis());
                int tab = raw.indexOf('\t');
                String s = tab >= 0 ? raw.substring(0, tab) : raw;
                String g = tab >= 0 ? raw.substring(tab + 1) : raw;
                int w = Math.max(s.length(), g.length());
                if (i > 0) {
                  surfTier.append("  ");
                  glossTier.append("  ");
                }
                surfTier.append(s).append(" ".repeat(w - s.length()));
                glossTier.append(g).append(" ".repeat(w - g.length()));
              }
              return surfTier.toString().stripTrailing()
                  + '\n'
                  + glossTier.toString().stripTrailing();
            })
        .collect(Collectors.joining("\n\n"));
  }

  private DependencyResponse runDependency(TextRequest req) {
    String text = clampText(req.text(), 4_000).trim();
    if (text.isEmpty() || dependencyParser == null) {
      return new DependencyResponse(0.0, 0, List.of(), "");
    }
    List<DependencySentenceDto> sentences = new ArrayList<>();
    StringBuilder allConllu = new StringBuilder();
    int totalTokens = 0;
    long t0 = System.nanoTime();
    synchronized (engineLock) {
      List<String> sents = TurkishSentenceExtractor.DEFAULT.fromParagraph(text);
      if (sents.isEmpty()) {
        sents = List.of(text);
      }
      int maxSents = 12;
      for (String s : sents) {
        if (s.isBlank()) {
          continue;
        }
        if (sentences.size() >= maxSents) {
          break;
        }
        DependencyTree tree = dependencyParser.parse(s);
        List<DependencyNodeDto> nodeDtos = new ArrayList<>(tree.size());
        for (DependencyNode n : tree.getNodes()) {
          nodeDtos.add(
              new DependencyNodeDto(
                  n.id(),
                  n.form(),
                  n.lemma(),
                  n.upos(),
                  n.xpos(),
                  n.feats(),
                  n.headId(),
                  n.deprel(),
                  n.misc()));
        }
        List<DependencyMwtDto> mwtDtos = new ArrayList<>();
        for (ConlluMwtSpan span : tree.getConlluSentence().mwtSpans()) {
          mwtDtos.add(new DependencyMwtDto(span.startId(), span.endId(), span.form()));
        }
        String sentConllu = tree.toConllu().trim();
        if (!allConllu.isEmpty() && !sentConllu.isEmpty()) {
          allConllu.append("\n\n");
        }
        allConllu.append(sentConllu);
        totalTokens += nodeDtos.size();
        sentences.add(new DependencySentenceDto(s, nodeDtos, mwtDtos, sentConllu));
      }
    }
    return new DependencyResponse(
        roundMs((System.nanoTime() - t0) / 1e6), totalTokens, sentences, allConllu.toString());
  }

  public NerResponse runNer(NerRequest req) {
    String text = clampText(req == null ? null : req.text(), 8_000).trim();
    boolean includeStructured = req == null || req.includeStructured() == null || req.includeStructured();
    if (text.isEmpty() || ner == null) {
      return new NerResponse(0.0, 0, 0, includeStructured, List.of());
    }
    TurkishNer activeNer = includeStructured ? ner : ner.withStructuredEntities(false);
    List<NerSentenceDto> sentenceDtos = new ArrayList<>();
    int totalTokens = 0;
    int totalEntities = 0;
    long t0 = System.nanoTime();
    synchronized (engineLock) {
      List<String> sents = TurkishSentenceExtractor.DEFAULT.fromDocument(text);
      if (sents.isEmpty()) {
        sents = List.of(text);
      }
      int maxSents = 24;
      for (String s : sents) {
        if (s.isBlank()) {
          continue;
        }
        if (sentenceDtos.size() >= maxSents) {
          break;
        }
        EntityRecognitionResult res = activeNer.recognize(s);
        List<NerEntityDto> entityDtos = new ArrayList<>(res.entities().size());
        for (EntitySpan e : res.entities()) {
          entityDtos.add(
              new NerEntityDto(
                  e.type(),
                  e.text(),
                  e.charStart(),
                  e.charEnd(),
                  e.tokenStart(),
                  e.tokenEnd(),
                  Math.round(e.confidence() * 1000.0) / 1000.0,
                  e.structured()));
        }
        totalTokens += res.tokens().size();
        totalEntities += entityDtos.size();
        sentenceDtos.add(new NerSentenceDto(res.text(), res.tokens().size(), entityDtos));
      }
    }
    return new NerResponse(
        roundMs((System.nanoTime() - t0) / 1e6),
        totalTokens,
        totalEntities,
        includeStructured,
        sentenceDtos);
  }

  private TokenizeResponse runTokenize(TextRequest req) {
    String text = clampText(req.text(), 10_000);
    long t0 = System.nanoTime();
    List<String> sents =
        text.isBlank() ? List.of() : TurkishSentenceExtractor.DEFAULT.fromParagraph(text);
    List<Token> rawToks = text.isEmpty() ? List.of() : TurkishTokenizer.DEFAULT.tokenize(text);
    double ms = roundMs((System.nanoTime() - t0) / 1e6);

    List<TokenDto> dtos = new ArrayList<>(rawToks.size());
    for (Token t : rawToks) {
      dtos.add(new TokenDto(t.getText(), t.getType().name(), t.getStart(), t.getEnd()));
    }
    return new TokenizeResponse(ms, sents, dtos);
  }

  private <R> void handlePost(
      HttpExchange ex, Class<R> reqType, Function<R, Object> handler) throws IOException {
    if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
      sendJson(ex, 405, Map.of("error", "Method not allowed"));
      return;
    }
    try (InputStream is = ex.getRequestBody()) {
      String raw = new String(is.readAllBytes(), StandardCharsets.UTF_8);
      R req = GSON.fromJson(raw.isBlank() ? "{}" : raw, reqType);
      sendJson(ex, 200, handler.apply(req));
    } catch (Exception e) {
      sendJson(
          ex, 500, Map.of("error", e.getMessage() == null ? "Internal error" : e.getMessage()));
    }
  }

  private void handleStatic(HttpExchange ex) throws IOException {
    String path = ex.getRequestURI().getPath();
    if (path == null || path.equals("/") || path.isBlank()) {
      path = "/index.html";
    }
    String cleanName =
        switch (path) {
          case "/index.html",
              "/deasciifiers",
              "/deasciifier",
              "/normalization",
              "/morphology",
              "/dependency",
              "/dependencies",
              "/ner",
              "/entities",
              "/tokenization",
              "/tokenizer" ->
              "index.html";
          case "/styles.css" -> "styles.css";
          case "/app.js" -> "app.js";
          default -> null;
        };
    if (cleanName == null) {
      sendText(ex, 404, "Not Found");
      return;
    }

    byte[] bytes = loadStaticAsset(cleanName);
    if (bytes == null) {
      sendText(ex, 500, "Missing static asset: " + cleanName);
      return;
    }

    String contentType =
        switch (cleanName) {
          case "styles.css" -> "text/css; charset=utf-8";
          case "app.js" -> "application/javascript; charset=utf-8";
          default -> "text/html; charset=utf-8";
        };
    sendBytes(ex, 200, contentType, bytes);
  }

  private static byte[] loadStaticAsset(String fileName) throws IOException {
    for (Path dir : DEV_STATIC_DIRS) {
      Path diskFile = dir.resolve(fileName);
      if (Files.exists(diskFile)) {
        return Files.readAllBytes(diskFile);
      }
    }
    try (InputStream is = ZemberekDemoServer.class.getResourceAsStream("/webdemo/" + fileName)) {
      return is == null ? null : is.readAllBytes();
    }
  }

  private static String clampText(String s, int maxLen) {
    if (s == null) {
      return "";
    }
    return s.length() > maxLen ? s.substring(0, maxLen) : s;
  }

  private static double roundMs(double ms) {
    return Math.round(ms * 1000.0) / 1000.0;
  }

  private static void sendJson(HttpExchange ex, int status, Object payload) throws IOException {
    sendBytes(
        ex, status, "application/json; charset=utf-8", GSON.toJson(payload).getBytes(StandardCharsets.UTF_8));
  }

  private static void sendText(HttpExchange ex, int status, String message) throws IOException {
    sendBytes(ex, status, "text/plain; charset=utf-8", message.getBytes(StandardCharsets.UTF_8));
  }

  private static void sendBytes(HttpExchange ex, int status, String contentType, byte[] bytes)
      throws IOException {
    ex.getResponseHeaders().set("Content-Type", contentType);
    ex.getResponseHeaders().set("Cache-Control", "no-store");
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(bytes);
    }
  }
}
