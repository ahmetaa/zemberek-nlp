package zemberek.training.disambiguation;

import com.beust.jcommander.JCommander;
import com.beust.jcommander.Parameter;
import com.beust.jcommander.ParameterException;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import zemberek.core.logging.Log;
import zemberek.core.text.TextUtil;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.analysis.AnalysisCache;
import zemberek.morphology.lexicon.RootLexicon;
import zemberek.tokenization.Token;
import zemberek.tokenization.TurkishSentenceExtractor;
import zemberek.tokenization.TurkishTokenizer;

/**
 * Stage 1: Multi-threaded corpus refiner.
 *
 * <p>Reads raw {@code .txt} files from {@code inputDir}, splits paragraphs into sentences, and
 * keeps sentences within {@code [minWords, maxWords]} whose tokens are all parseable by {@link
 * TurkishMorphology} (without loading an ambiguity resolver) and free of {@code [}-prefixed tokens
 * that conflict with Zemberek's {@code .zemberek.txt} reader.
 */
public class RefineCorpus {

  @Parameter(names = {"--inputDir", "-i"}, required = true,
      description = "Directory containing input .txt corpus files.")
  public Path inputDir;

  @Parameter(names = {"--outputDir", "-o"}, required = true,
      description = "Directory where refined .txt corpus files will be written.")
  public Path outputDir;

  @Parameter(names = {"--reportOut", "-r"},
      description = "Optional Markdown summary report output path.")
  public Path reportOut;

  @Parameter(names = {"--threads", "-t"}, description = "Number of worker threads.")
  public int threads = 16;

  @Parameter(names = {"--minWords"}, description = "Minimum word count per sentence (inclusive).")
  public int minWords = 5;

  @Parameter(names = {"--maxWords"}, description = "Maximum word count per sentence (inclusive).")
  public int maxWords = 30;

  @Parameter(names = {"--maxLinesPerFile"},
      description = "Max input lines per file (-1 = unlimited).")
  public int maxLinesPerFile = -1;

  @Parameter(names = {"--maxFiles"}, description = "Max input files to process (-1 = all).")
  public int maxFiles = -1;

  @Parameter(names = {"--batchSize"}, description = "Input lines per parallel worker batch.")
  public int batchSize = 1000;

  @Parameter(names = {"-h", "--help"}, help = true, description = "Show usage.")
  public boolean help;

  private static final class FileStats {
    final String fileName;
    final AtomicLong total = new AtomicLong();
    final AtomicLong accepted = new AtomicLong();
    final AtomicLong tooShort = new AtomicLong();
    final AtomicLong tooLong = new AtomicLong();
    final AtomicLong bracketRejected = new AtomicLong();
    final AtomicLong unparseable = new AtomicLong();
    long elapsedMs;

    FileStats(String fileName) {
      this.fileName = fileName;
    }
  }

  public static void main(String[] args) throws Exception {
    RefineCorpus app = new RefineCorpus();
    JCommander jc = JCommander.newBuilder().addObject(app).programName("RefineCorpus").build();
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
    if (!Files.isDirectory(inputDir)) {
      throw new IllegalArgumentException("Input directory does not exist: " + inputDir);
    }
    Files.createDirectories(outputDir);

    List<Path> inputFiles;
    try (Stream<Path> stream = Files.list(inputDir)) {
      Stream<Path> txt = stream
          .filter(Files::isRegularFile)
          .filter(p -> p.getFileName().toString().endsWith(".txt"))
          .sorted(Comparator.comparing(p -> p.getFileName().toString()));
      if (maxFiles > 0) {
        txt = txt.limit(maxFiles);
      }
      inputFiles = txt.toList();
    }

    Log.info("RefineCorpus: %d files | words=[%d, %d] | threads=%d | out=%s",
        inputFiles.size(), minWords, maxWords, threads, outputDir);

    RootLexicon lexicon = RootLexicon.getDefault();
    AnalysisCache cache = AnalysisCache.builder().dynamicCacheSize(100_000, 1_000_000).build();
    TurkishSentenceExtractor sentenceExtractor = TurkishSentenceExtractor.DEFAULT;
    TurkishTokenizer tokenizer = TurkishTokenizer.DEFAULT;
    ThreadLocal<TurkishMorphology> threadMorph = ThreadLocal.withInitial(() ->
        TurkishMorphology.builder()
            .setLexicon(lexicon)
            .setCache(cache)
            .setTokenizer(tokenizer)
            .build());

    ExecutorService executor = Executors.newFixedThreadPool(threads);
    Semaphore inFlight = new Semaphore(threads * 2);
    List<FileStats> allStats = new ArrayList<>(inputFiles.size());
    long globalStart = System.currentTimeMillis();

    try {
      for (int i = 0; i < inputFiles.size(); i++) {
        Path inFile = inputFiles.get(i);
        String name = inFile.getFileName().toString();
        Path outFile = outputDir.resolve(name);
        FileStats stats = new FileStats(name);
        allStats.add(stats);
        long fileStart = System.currentTimeMillis();

        Object writeLock = new Object();
        List<Future<?>> futures = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(inFile, StandardCharsets.UTF_8);
             BufferedWriter writer = Files.newBufferedWriter(outFile, StandardCharsets.UTF_8)) {
          List<String> batch = new ArrayList<>(batchSize);
          String line;
          long linesRead = 0;
          while ((line = reader.readLine()) != null) {
            linesRead++;
            if (!line.isBlank()) {
              batch.add(line);
              if (batch.size() >= batchSize) {
                submitBatch(batch, executor, inFlight, futures, threadMorph,
                    sentenceExtractor, tokenizer, writer, writeLock, stats);
                batch = new ArrayList<>(batchSize);
              }
            }
            if (maxLinesPerFile > 0 && linesRead >= maxLinesPerFile) {
              break;
            }
          }
          if (!batch.isEmpty()) {
            submitBatch(batch, executor, inFlight, futures, threadMorph,
                sentenceExtractor, tokenizer, writer, writeLock, stats);
          }
          for (Future<?> f : futures) {
            f.get();
          }
        }

        stats.elapsedMs = System.currentTimeMillis() - fileStart;
        Log.info("[%d/%d] %s -> %,d / %,d kept (short=%,d, long=%,d, bracket=%,d, unparsed=%,d) in %.2f s",
            i + 1, inputFiles.size(), name,
            stats.accepted.get(), stats.total.get(),
            stats.tooShort.get(), stats.tooLong.get(),
            stats.bracketRejected.get(), stats.unparseable.get(),
            stats.elapsedMs / 1000.0);
      }
    } finally {
      executor.shutdown();
      executor.awaitTermination(1, TimeUnit.HOURS);
    }

    long totalMs = System.currentTimeMillis() - globalStart;
    if (reportOut != null) {
      writeReport(allStats, totalMs);
      Log.info("Finished in %.2f s. Report written to %s", totalMs / 1000.0, reportOut.toAbsolutePath());
    } else {
      Log.info("Finished in %.2f s.", totalMs / 1000.0);
    }
  }

  private void submitBatch(
      List<String> lines,
      ExecutorService executor,
      Semaphore inFlight,
      List<Future<?>> futures,
      ThreadLocal<TurkishMorphology> threadMorph,
      TurkishSentenceExtractor extractor,
      TurkishTokenizer tokenizer,
      BufferedWriter writer,
      Object writeLock,
      FileStats stats) throws InterruptedException {
    inFlight.acquire();
    futures.add(executor.submit(() -> {
      try {
        TurkishMorphology morphology = threadMorph.get();
        StringBuilder out = new StringBuilder(lines.size() * 64);
        long total = 0, accepted = 0, tooShort = 0, tooLong = 0, bracket = 0, unparsed = 0;

        for (String raw : lines) {
          String cleaned = TextUtil.normalizeSpacesAndSoftHyphens(raw);
          if (cleaned.isEmpty()) {
            continue;
          }
          for (String s : extractor.fromParagraph(cleaned)) {
            String sentence = s.trim();
            if (sentence.isEmpty()) {
              continue;
            }
            total++;
            List<Token> tokens = tokenizer.tokenize(TextUtil.normalizeQuotesHyphens(sentence));

            int wordCount = 0;
            boolean hasBracketToken = false;
            for (Token tok : tokens) {
              if (tok.getText().startsWith("[")) {
                hasBracketToken = true;
                break;
              }
              if (tok.getType() != Token.Type.Punctuation) {
                wordCount++;
              }
            }
            if (hasBracketToken) {
              bracket++;
              continue;
            }
            if (wordCount < minWords) {
              tooShort++;
              continue;
            }
            if (wordCount > maxWords) {
              tooLong++;
              continue;
            }

            boolean allParsed = true;
            for (Token tok : tokens) {
              if (!morphology.analyze(tok).isCorrect()) {
                allParsed = false;
                break;
              }
            }
            if (!allParsed) {
              unparsed++;
              continue;
            }
            accepted++;
            out.append(sentence).append('\n');
          }
        }

        stats.total.addAndGet(total);
        stats.accepted.addAndGet(accepted);
        stats.tooShort.addAndGet(tooShort);
        stats.tooLong.addAndGet(tooLong);
        stats.bracketRejected.addAndGet(bracket);
        stats.unparseable.addAndGet(unparsed);

        if (!out.isEmpty()) {
          synchronized (writeLock) {
            writer.write(out.toString());
          }
        }
      } catch (IOException e) {
        throw new RuntimeException("Failed writing refined sentences for " + stats.fileName, e);
      } finally {
        inFlight.release();
      }
    }));
  }

  private void writeReport(List<FileStats> allStats, long totalMs) throws IOException {
    if (reportOut.getParent() != null) {
      Files.createDirectories(reportOut.getParent());
    }
    StringBuilder md = new StringBuilder();
    md.append("# Corpus Refinement Summary\n\n");
    md.append(String.format(Locale.ROOT,
        "- Timestamp: `%s`\n- Word bounds: `[%d, %d]`\n- Elapsed: `%.2f s`\n\n",
        Instant.now(), minWords, maxWords, totalMs / 1000.0));
    md.append("| File | Kept | Total | Keep % | Too Short | Too Long | Bracket | Unparsed | Time (s) |\n");
    md.append("| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
    long sumKept = 0, sumTotal = 0, sumShort = 0, sumLong = 0, sumBracket = 0, sumUnparsed = 0;
    for (FileStats s : allStats) {
      long k = s.accepted.get(), t = s.total.get();
      sumKept += k;
      sumTotal += t;
      sumShort += s.tooShort.get();
      sumLong += s.tooLong.get();
      sumBracket += s.bracketRejected.get();
      sumUnparsed += s.unparseable.get();
      md.append(String.format(Locale.ROOT,
          "| `%s` | %,d | %,d | %.1f%% | %,d | %,d | %,d | %,d | %.2f |\n",
          s.fileName, k, t, t > 0 ? 100.0 * k / t : 0.0,
          s.tooShort.get(), s.tooLong.get(), s.bracketRejected.get(), s.unparseable.get(),
          s.elapsedMs / 1000.0));
    }
    md.append(String.format(Locale.ROOT,
        "| **Total** | **%,d** | **%,d** | **%.1f%%** | **%,d** | **%,d** | **%,d** | **%,d** | **%.2f** |\n",
        sumKept, sumTotal, sumTotal > 0 ? 100.0 * sumKept / sumTotal : 0.0,
        sumShort, sumLong, sumBracket, sumUnparsed, totalMs / 1000.0));
    Files.writeString(reportOut, md.toString(), StandardCharsets.UTF_8);
  }
}
