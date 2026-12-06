package zemberek.training.disambiguation;

import com.beust.jcommander.JCommander;
import com.beust.jcommander.Parameter;
import com.beust.jcommander.ParameterException;
import com.google.gson.GsonBuilder;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import zemberek.core.logging.Log;
import zemberek.core.text.TextUtil;
import zemberek.core.turkish.SecondaryPos;
import zemberek.morphology.TurkishMorphology;
import zemberek.morphology.analysis.AnalysisCache;
import zemberek.morphology.analysis.SingleAnalysis;
import zemberek.morphology.analysis.WordAnalysis;
import zemberek.morphology.lexicon.DictionaryItem;
import zemberek.morphology.lexicon.RootLexicon;
import zemberek.tokenization.Token;
import zemberek.tokenization.TurkishTokenizer;

/**
 * Stage 2: Balanced slice selector for Turkish morphological disambiguation.
 *
 * <p>Samples evenly across refined {@code .txt} domain corpora, filters for clean Turkish
 * sentences, enforces exact-hash and 4-gram shingle deduplication / leakage firewalls, then builds:
 * <ul>
 *   <li><b>Unbiased test slices</b> ({@code test_slices/test_slice_XXX.txt}): domain-stratified
 *       random sampling isolated from training via 4-gram shingles.
 *   <li><b>Diverse training slices</b> ({@code train_slices/train_slice_XXX.txt}): lazy-greedy
 *       submodular selection balancing length buckets (35% / 40% / 25%), domain caps, global
 *       morphological signature coverage, {@code (signature, lemma)} coverage, and per-slice
 *       signature diversity.
 * </ul>
 */
public class SentenceSelector {

  private static final Locale TR = Locale.forLanguageTag("tr");
  private static final int SAMPLE_OFFSETS_PER_FILE = 20;
  private static final int MAX_WORD_CACHE_SIZE = 500_000;
  private static final long FNV_OFFSET = 0xcbf29ce484222325L;
  private static final long FNV_PRIME = 0x100000001b3L;
  // 20-step cycle: 7 short (35%), 8 medium (40%), 5 long (25%)
  private static final int[] LENGTH_CYCLE = {
    1, 0, 2, 1, 0, 1, 2, 0, 1, 0, 2, 1, 0, 1, 2, 0, 1, 2, 0, 1
  };
  private static final String[] BLOCKED_SUBSTRINGS = {
    "..", "http", "www.", " vs.", " vb.", ":)", ":(", ";)", ":D", ":-)", ":-("
  };

  @Parameter(names = {"-i", "--inputDir"}, required = true,
      description = "Directory containing refined .txt corpus files.")
  public Path inputDir;

  @Parameter(names = {"-o", "--outputDir"}, required = true,
      description = "Output directory for test_slices/ and train_slices/.")
  public Path outputDir;

  @Parameter(names = {"-s", "--summaryOut"},
      description = "Optional JSON summary manifest output file.")
  public Path summaryOut;

  @Parameter(names = {"-t", "--threads"}, description = "Number of worker threads.")
  public int threads = 16;

  @Parameter(names = {"-m", "--maxLinesPerFile"},
      description = "Max candidate lines sampled per file across 20 evenly-spaced byte offsets.")
  public int maxLinesPerFile = 55_000;

  @Parameter(names = {"--minWords"}, description = "Minimum words per sentence (excl. punctuation).")
  public int minWords = 7;

  @Parameter(names = {"--maxWords"}, description = "Maximum words per sentence (excl. punctuation).")
  public int maxWords = 15;

  @Parameter(names = {"--numTestSlices"}, description = "Number of unbiased test slices to write.")
  public int numTestSlices = 10;

  @Parameter(names = {"--numTrainSlices"}, description = "Number of diverse train slices to write.")
  public int numTrainSlices = 100;

  @Parameter(names = {"--sliceSize"}, description = "Sentences per slice.")
  public int sliceSize = 1000;

  @Parameter(names = {"--seed"}, description = "Random seed for stratified test shuffling.")
  public long seed = 42L;

  @Parameter(names = {"--excludeShinglesFrom"},
      description = "Comma-separated or repeatable paths to existing slice .txt files or dirs to exclude.")
  public List<String> excludeShinglesFrom = new ArrayList<>();

  @Parameter(names = {"-h", "--help"}, help = true, description = "Show usage.")
  public boolean help;

  private record WordInfo(boolean valid, boolean ambiguous, String sigKey, String lemmaKey) {}

  private record RawCandidate(
      String text, long[] shingles, short domainId, byte wordCount, String[] sigKeys, String[] lemmaKeys) {}

  private static final class Candidate {
    final int id;
    final String text;
    final long[] shingles;
    final short domainId;
    final byte lengthBucket;
    final float lengthNorm;
    final int[] sigIds;
    final int[] lemmaIds;
    double cachedScore;
    int scoreEpoch;

    Candidate(int id, String text, long[] shingles, short domainId, byte lengthBucket,
        float lengthNorm, int[] sigIds, int[] lemmaIds) {
      this.id = id;
      this.text = text;
      this.shingles = shingles;
      this.domainId = domainId;
      this.lengthBucket = lengthBucket;
      this.lengthNorm = lengthNorm;
      this.sigIds = sigIds;
      this.lemmaIds = lemmaIds;
    }
  }

  private final ConcurrentHashMap<String, WordInfo> wordCache = new ConcurrentHashMap<>(100_000);

  public static void main(String[] args) throws Exception {
    SentenceSelector app = new SentenceSelector();
    JCommander jc = JCommander.newBuilder().addObject(app).programName("SentenceSelector").build();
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
    long startMs = System.currentTimeMillis();
    if (!Files.isDirectory(inputDir)) {
      throw new IllegalArgumentException("Input directory does not exist: " + inputDir);
    }

    List<Path> files;
    try (Stream<Path> stream = Files.list(inputDir)) {
      files = stream
          .filter(Files::isRegularFile)
          .filter(p -> p.getFileName().toString().endsWith(".txt"))
          .sorted(Comparator.comparing(p -> p.getFileName().toString()))
          .toList();
    }
    if (files.isEmpty()) {
      throw new IllegalArgumentException("No .txt files found in: " + inputDir);
    }

    RootLexicon lexicon = RootLexicon.getDefault();
    AnalysisCache sharedCache = AnalysisCache.builder().dynamicCacheSize(100_000, 1_000_000).build();
    TurkishTokenizer tokenizer = TurkishTokenizer.DEFAULT;
    ThreadLocal<TurkishMorphology> threadMorph = ThreadLocal.withInitial(() ->
        TurkishMorphology.builder().setLexicon(lexicon).setCache(sharedCache).setTokenizer(tokenizer).build());

    ConcurrentHashMap<Long, Boolean> seenExactHashes = new ConcurrentHashMap<>(250_000);
    Set<Long> excludedShingles = new HashSet<>(256_000);
    int externalFirewallSents = 0;
    if (!excludeShinglesFrom.isEmpty()) {
      externalFirewallSents = loadExternalFirewall(excludeShinglesFrom, tokenizer, seenExactHashes, excludedShingles);
      Log.info("Loaded external firewall: %,d sentences (%,d 4-gram shingles).",
          externalFirewallSents, excludedShingles.size());
    }

    // Stage 0: Parallel multi-offset sampling across domain files
    AtomicLong rawRead = new AtomicLong();
    AtomicLong rejectedHygiene = new AtomicLong();
    AtomicLong rejectedAmbig = new AtomicLong();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<RawCandidate> rawCandidates = new ArrayList<>();
    try {
      List<Future<List<RawCandidate>>> futures = new ArrayList<>(files.size());
      for (int d = 0; d < files.size(); d++) {
        final Path f = files.get(d);
        final short domainId = (short) d;
        futures.add(pool.submit(() ->
            sampleFile(f, domainId, threadMorph.get(), tokenizer, rawRead, rejectedHygiene, rejectedAmbig, seenExactHashes)));
      }
      for (Future<List<RawCandidate>> fut : futures) {
        rawCandidates.addAll(fut.get());
      }
      wordCache.clear();
      seenExactHashes.clear();

      // Index unique signatures and (signature, lemma) pairs into compact int IDs
      Map<String, Integer> sigToId = new HashMap<>(65_536);
      Map<String, Integer> lemmaToId = new HashMap<>(250_000);
      List<Candidate> allCandidates = new ArrayList<>(rawCandidates.size());
      int span = Math.max(1, maxWords - minWords + 1);
      int b1 = minWords + span / 3 - 1;
      int b2 = minWords + (2 * span) / 3 - 1;

      for (int i = 0; i < rawCandidates.size(); i++) {
        RawCandidate rc = rawCandidates.get(i);
        int m = rc.sigKeys.length;
        int[] sIds = new int[m];
        int[] lIds = new int[m];
        for (int k = 0; k < m; k++) {
          sIds[k] = sigToId.computeIfAbsent(rc.sigKeys[k], key -> sigToId.size());
          lIds[k] = lemmaToId.computeIfAbsent(rc.lemmaKeys[k], key -> lemmaToId.size());
        }
        byte bucket = (byte) (rc.wordCount <= b1 ? 0 : (rc.wordCount <= b2 ? 1 : 2));
        float norm = (float) (Math.pow(Math.max(2, m), 0.55) * Math.pow(Math.max(5, rc.wordCount), 0.35));
        allCandidates.add(new Candidate(i, rc.text, rc.shingles, rc.domainId, bucket, norm, sIds, lIds));
      }
      rawCandidates.clear();

      int numSigs = sigToId.size();
      int numLemmas = lemmaToId.size();
      Log.info("Sampled %,d lines -> %,d candidates (rejected: hygiene=%,d, ambig=%,d) | %,d sigs, %,d (sig,lemma) pairs.",
          rawRead.get(), allCandidates.size(), rejectedHygiene.get(), rejectedAmbig.get(), numSigs, numLemmas);

      BitSet used = new BitSet(allCandidates.size());
      int extBlocked = markShingleLeaks(allCandidates, used, excludedShingles);
      if (extBlocked > 0) {
        Log.info("Excluded %,d candidates overlapping external shingle firewall.", extBlocked);
      }

      // Stage 1: Unbiased domain-stratified test slices
      List<List<Candidate>> testSlices = selectTestSlices(allCandidates, used, excludedShingles, files.size());
      int testBlocked = markShingleLeaks(allCandidates, used, excludedShingles);
      int testTotal = testSlices.stream().mapToInt(List::size).sum();
      Log.info("Stage 1: selected %,d test sentences (%d slices); blocked %,d overlapping train candidates.",
          testTotal, testSlices.size(), testBlocked);

      // Stage 2: Diverse lazy-greedy submodular training slices
      List<List<Candidate>> trainSlices =
          selectTrainSlices(allCandidates, used, files.size(), numSigs, numLemmas, pool);
      int trainTotal = trainSlices.stream().mapToInt(List::size).sum();

      // Stage 3: Write slice files
      writeSlices(outputDir.resolve("test_slices"), "test_slice", testSlices);
      writeSlices(outputDir.resolve("train_slices"), "train_slice", trainSlices);

      long elapsedMs = System.currentTimeMillis() - startMs;
      int[] trainCov = countCoverage(trainSlices, numSigs, numLemmas);
      int[] testCov = countCoverage(testSlices, numSigs, numLemmas);
      Log.info("Done in %.2f s | test=%,d (%d sigs, %d lemmas) | train=%,d (%d/%d sigs, %d/%d lemmas) | out=%s",
          elapsedMs / 1000.0, testTotal, testCov[0], testCov[1],
          trainTotal, trainCov[0], numSigs, trainCov[1], numLemmas, outputDir.toAbsolutePath());

      if (summaryOut != null) {
        writeSummary(summaryOut, files.size(), externalFirewallSents, extBlocked, testBlocked,
            allCandidates.size(), numSigs, numLemmas, testSlices.size(), testTotal, testCov,
            trainSlices.size(), trainTotal, trainCov, elapsedMs);
      }
    } finally {
      pool.shutdown();
    }
  }

  private List<List<Candidate>> selectTestSlices(
      List<Candidate> all, BitSet used, Set<Long> excludedShingles, int numDomains) {
    List<List<Candidate>> byDomain = new ArrayList<>(numDomains);
    for (int d = 0; d < numDomains; d++) {
      byDomain.add(new ArrayList<>());
    }
    for (Candidate c : all) {
      if (!used.get(c.id)) {
        byDomain.get(c.domainId).add(c);
      }
    }
    Random rng = new Random(seed);
    for (List<Candidate> list : byDomain) {
      Collections.shuffle(list, rng);
    }

    int[] cursors = new int[numDomains];
    int dCursor = 0;
    List<List<Candidate>> slices = new ArrayList<>(numTestSlices);
    for (int s = 0; s < numTestSlices; s++) {
      List<Candidate> slice = new ArrayList<>(sliceSize);
      int emptyPasses = 0;
      while (slice.size() < sliceSize && emptyPasses < numDomains) {
        List<Candidate> domPool = byDomain.get(dCursor);
        boolean picked = false;
        while (cursors[dCursor] < domPool.size()) {
          Candidate c = domPool.get(cursors[dCursor]++);
          if (used.get(c.id) || isNearDuplicate(c.shingles, excludedShingles)) {
            continue;
          }
          used.set(c.id);
          addShingles(c.shingles, excludedShingles);
          slice.add(c);
          picked = true;
          break;
        }
        emptyPasses = picked ? 0 : emptyPasses + 1;
        dCursor = (dCursor + 1) % numDomains;
      }
      slices.add(slice);
    }
    return slices;
  }

  private List<List<Candidate>> selectTrainSlices(
      List<Candidate> all, BitSet used, int numDomains, int numSigs, int numLemmas, ExecutorService pool)
      throws Exception {
    int[] globalSig = new int[numSigs];
    int[] globalLemma = new int[numLemmas];
    int[] localSig = new int[numSigs];
    Set<Long> usedTrainShingles = new HashSet<>(512_000);

    List<List<Candidate>> buckets = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
    for (Candidate c : all) {
      if (!used.get(c.id)) {
        buckets.get(c.lengthBucket).add(c);
      }
    }

    int maxPerDomain = Math.max(40, (int) Math.ceil((sliceSize * 1.30) / Math.max(1, numDomains)));
    Comparator<Candidate> byScoreDesc = (a, b) -> Double.compare(b.cachedScore, a.cachedScore);
    List<PriorityQueue<Candidate>> pqs = List.of(
        new PriorityQueue<>(Math.max(16, buckets.get(0).size()), byScoreDesc),
        new PriorityQueue<>(Math.max(16, buckets.get(1).size()), byScoreDesc),
        new PriorityQueue<>(Math.max(16, buckets.get(2).size()), byScoreDesc));

    List<List<Candidate>> slices = new ArrayList<>(numTrainSlices);
    int epoch = 1;
    int totalSelected = 0;

    for (int sIdx = 0; sIdx < numTrainSlices; sIdx++) {
      Arrays.fill(localSig, 0);
      int[] domainCounts = new int[numDomains];
      final int startEpoch = epoch;

      List<Callable<Void>> tasks = new ArrayList<>(threads * 3);
      for (int b = 0; b < 3; b++) {
        List<Candidate> bList = buckets.get(b);
        int chunk = Math.max(1, (bList.size() + threads - 1) / threads);
        for (int s = 0; s < bList.size(); s += chunk) {
          int from = s;
          int to = Math.min(bList.size(), s + chunk);
          tasks.add(() -> {
            for (int i = from; i < to; i++) {
              Candidate c = bList.get(i);
              if (!used.get(c.id)) {
                c.cachedScore = score(c, globalSig, globalLemma, localSig);
                c.scoreEpoch = startEpoch;
              }
            }
            return null;
          });
        }
      }
      pool.invokeAll(tasks);

      for (int b = 0; b < 3; b++) {
        PriorityQueue<Candidate> pq = pqs.get(b);
        pq.clear();
        List<Candidate> bList = buckets.get(b);
        bList.removeIf(c -> used.get(c.id));
        pq.addAll(bList);
      }

      List<Candidate> slice = new ArrayList<>(sliceSize);
      int step = 0;
      while (slice.size() < sliceSize) {
        int target = LENGTH_CYCLE[step++ % LENGTH_CYCLE.length];
        Candidate pick = popBest(pqs.get(target), used, usedTrainShingles, domainCounts,
            maxPerDomain, globalSig, globalLemma, localSig, epoch);
        if (pick == null) {
          for (int alt = 0; alt < 3 && pick == null; alt++) {
            pick = popBest(pqs.get(alt), used, usedTrainShingles, domainCounts,
                Integer.MAX_VALUE, globalSig, globalLemma, localSig, epoch);
          }
        }
        if (pick == null) {
          Log.warn("Candidate pool exhausted at train slice %d (%d/%d sentences).",
              sIdx + 1, slice.size(), sliceSize);
          break;
        }
        used.set(pick.id);
        domainCounts[pick.domainId]++;
        addShingles(pick.shingles, usedTrainShingles);
        for (int k = 0; k < pick.sigIds.length; k++) {
          globalSig[pick.sigIds[k]]++;
          localSig[pick.sigIds[k]]++;
          globalLemma[pick.lemmaIds[k]]++;
        }
        slice.add(pick);
        totalSelected++;
        epoch++;
      }

      slices.add(slice);
      if (sIdx == 0 || (sIdx + 1) % 10 == 0 || sIdx == numTrainSlices - 1) {
        Log.info("  Train slice %03d/%03d complete (%,d selected).", sIdx + 1, numTrainSlices, totalSelected);
      }
    }
    return slices;
  }

  private static Candidate popBest(
      PriorityQueue<Candidate> pq, BitSet used, Set<Long> usedShingles,
      int[] domainCounts, int maxPerDomain,
      int[] globalSig, int[] globalLemma, int[] localSig, int epoch) {
    while (!pq.isEmpty()) {
      Candidate top = pq.poll();
      if (used.get(top.id) || domainCounts[top.domainId] >= maxPerDomain) {
        continue;
      }
      if (isNearDuplicate(top.shingles, usedShingles)) {
        used.set(top.id);
        continue;
      }
      if (top.scoreEpoch == epoch) {
        return top;
      }
      double exact = score(top, globalSig, globalLemma, localSig);
      top.cachedScore = exact;
      top.scoreEpoch = epoch;
      if (pq.isEmpty() || exact >= pq.peek().cachedScore) {
        return top;
      }
      pq.add(top);
    }
    return null;
  }

  private static double score(Candidate c, int[] globalSig, int[] globalLemma, int[] localSig) {
    double sum = 0.0;
    for (int k = 0; k < c.sigIds.length; k++) {
      int sId = c.sigIds[k];
      sum += (3.0 / (1.0 + globalSig[sId]))
          + (2.0 / (1.0 + globalLemma[c.lemmaIds[k]]))
          + (1.0 / (1.0 + localSig[sId]));
    }
    return sum / c.lengthNorm;
  }

  private List<RawCandidate> sampleFile(
      Path file, short domainId, TurkishMorphology morph, TurkishTokenizer tokenizer,
      AtomicLong rawRead, AtomicLong rejHygiene, AtomicLong rejAmbig,
      ConcurrentHashMap<Long, Boolean> seenExactHashes) {
    List<RawCandidate> out = new ArrayList<>();
    try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
      long len = ch.size();
      if (len == 0) {
        return out;
      }
      int offsets = len < 1_048_576L ? 1 : SAMPLE_OFFSETS_PER_FILE;
      int perOffset = Math.max(1, maxLinesPerFile / offsets);
      for (int s = 0; s < offsets; s++) {
        ch.position((len * s) / offsets);
        CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE);
        BufferedReader reader = new BufferedReader(Channels.newReader(ch, dec, 65_536), 65_536);
        if (s > 0) {
          reader.readLine(); // align to next newline boundary
        }
        int read = 0;
        String raw;
        while (read < perOffset && (raw = reader.readLine()) != null) {
          String line = TextUtil.normalizeQuotesHyphens(raw.trim());
          if (line.isEmpty()) {
            continue;
          }
          read++;
          rawRead.incrementAndGet();
          RawCandidate cand = evaluateLine(line, domainId, morph, tokenizer, rejHygiene, rejAmbig, seenExactHashes);
          if (cand != null) {
            out.add(cand);
          }
        }
      }
    } catch (IOException e) {
      Log.error("Failed reading %s: %s", file, e.getMessage());
    }
    return out;
  }

  private RawCandidate evaluateLine(
      String line, short domainId, TurkishMorphology morph, TurkishTokenizer tokenizer,
      AtomicLong rejHygiene, AtomicLong rejAmbig, ConcurrentHashMap<Long, Boolean> seenExactHashes) {
    int charLen = line.length();
    if (charLen < 25 || charLen > 200) {
      rejHygiene.incrementAndGet();
      return null;
    }
    char first = line.charAt(0);
    char last = line.charAt(charLen - 1);
    if (!Character.isUpperCase(first) || (last != '.' && last != '?' && last != '!')
        || !isCleanTurkishChars(line)) {
      rejHygiene.incrementAndGet();
      return null;
    }
    for (String bad : BLOCKED_SUBSTRINGS) {
      if (line.contains(bad)) {
        rejHygiene.incrementAndGet();
        return null;
      }
    }

    List<String> words = new ArrayList<>();
    int digitWords = 0;
    int singleChars = 0;
    for (Token tok : tokenizer.tokenize(line)) {
      if (tok.getType() == Token.Type.Punctuation || tok.getText().isEmpty()) {
        continue;
      }
      String w = tok.getText();
      words.add(w);
      if (w.length() == 1 && !w.equalsIgnoreCase("o")) {
        singleChars++;
      }
      for (int i = 0; i < w.length(); i++) {
        if (Character.isDigit(w.charAt(i))) {
          digitWords++;
          break;
        }
      }
    }
    int n = words.size();
    if (n < minWords || n > maxWords || digitWords * 4 > n || singleChars > 2) {
      rejHygiene.incrementAndGet();
      return null;
    }

    List<String> lowerWords = new ArrayList<>(n);
    Map<String, Integer> freq = new HashMap<>(n * 2);
    for (String w : words) {
      String lw = w.toLowerCase(TR);
      lowerWords.add(lw);
      if (freq.merge(lw, 1, Integer::sum) >= 3) {
        rejHygiene.incrementAndGet();
        return null;
      }
    }
    if (seenExactHashes.putIfAbsent(sentenceHash(lowerWords), Boolean.TRUE) != null) {
      rejHygiene.incrementAndGet();
      return null;
    }

    WordInfo[] infos = new WordInfo[n];
    int ambigCount = 0;
    for (int i = 0; i < n; i++) {
      String surface = words.get(i);
      WordInfo info = wordCache.get(surface);
      if (info == null) {
        info = analyzeWord(morph.analyze(surface));
        if (wordCache.size() < MAX_WORD_CACHE_SIZE) {
          WordInfo prev = wordCache.putIfAbsent(surface, info);
          if (prev != null) {
            info = prev;
          }
        }
      }
      if (!info.valid) {
        rejHygiene.incrementAndGet();
        return null;
      }
      infos[i] = info;
      if (info.ambiguous) {
        ambigCount++;
      }
    }

    // Require at least 2 ambiguous tokens and at least 1 unambiguous anchor
    if (ambigCount < 2 || ambigCount >= n) {
      rejAmbig.incrementAndGet();
      return null;
    }

    String[] sigKeys = new String[ambigCount];
    String[] lemmaKeys = new String[ambigCount];
    int idx = 0;
    for (WordInfo info : infos) {
      if (info.ambiguous) {
        sigKeys[idx] = info.sigKey;
        lemmaKeys[idx] = info.lemmaKey;
        idx++;
      }
    }
    return new RawCandidate(line, shingles4(lowerWords), domainId, (byte) n, sigKeys, lemmaKeys);
  }

  private static WordInfo analyzeWord(WordAnalysis wa) {
    if (!wa.isCorrect()) {
      return new WordInfo(false, false, null, null);
    }
    // Deduplicate byte-identical formatLong() homograph twins
    List<SingleAnalysis> unique = new ArrayList<>(wa.analysisCount());
    Set<String> seenKeys = new HashSet<>(wa.analysisCount() * 2);
    for (SingleAnalysis sa : wa.getAnalysisResults()) {
      if (seenKeys.add(sa.formatLong())) {
        unique.add(sa);
      }
    }
    if (unique.size() <= 1) {
      return new WordInfo(true, false, null, null);
    }

    String[] descs = new String[unique.size()];
    Set<String> lemmas = new TreeSet<>();
    for (int i = 0; i < unique.size(); i++) {
      SingleAnalysis sa = unique.get(i);
      DictionaryItem item = sa.getDictionaryItem();
      lemmas.add(item.lemma);
      descs[i] = morphSignature(sa, item);
    }
    Arrays.sort(descs);
    for (int i = 1; i < descs.length; i++) {
      if (descs[i].equals(descs[i - 1])) {
        descs[i] = descs[i] + "#ALT";
      }
    }
    String sigKey = String.join(" || ", descs);
    return new WordInfo(true, true, sigKey, sigKey + "@@" + String.join("/", lemmas));
  }

  private static String morphSignature(SingleAnalysis sa, DictionaryItem item) {
    StringBuilder sb = new StringBuilder(32);
    for (int g = 0; g < sa.groupCount(); g++) {
      if (g > 0) {
        sb.append("->");
      }
      List<SingleAnalysis.MorphemeData> ms = sa.getGroup(g).getMorphemes();
      for (int m = 0; m < ms.size(); m++) {
        if (m > 0) {
          sb.append('+');
        }
        sb.append(ms.get(m).morpheme.id);
        if (g == 0 && m == 0 && item.secondaryPos != SecondaryPos.None) {
          sb.append(',').append(item.secondaryPos.shortForm);
        }
      }
    }
    return sb.toString();
  }

  private static int loadExternalFirewall(
      List<String> specs, TurkishTokenizer tokenizer,
      ConcurrentHashMap<Long, Boolean> seenExactHashes, Set<Long> excludedShingles)
      throws IOException {
    List<Path> paths = new ArrayList<>();
    for (String spec : specs) {
      for (String part : spec.split(",")) {
        String trimmed = part.trim();
        if (trimmed.isEmpty()) {
          continue;
        }
        Path p = Paths.get(trimmed);
        if (!Files.exists(p)) {
          throw new IllegalArgumentException("Firewall path not found: " + p);
        }
        if (Files.isDirectory(p)) {
          try (Stream<Path> s = Files.walk(p)) {
            s.filter(Files::isRegularFile)
                .filter(f -> f.getFileName().toString().endsWith(".txt"))
                .sorted()
                .forEach(paths::add);
          }
        } else {
          paths.add(p);
        }
      }
    }

    int count = 0;
    for (Path f : paths) {
      try (BufferedReader br = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
        String raw;
        while ((raw = br.readLine()) != null) {
          String line = TextUtil.normalizeQuotesHyphens(raw.trim());
          if (line.isEmpty()) {
            continue;
          }
          List<String> lower = new ArrayList<>();
          for (Token tok : tokenizer.tokenize(line)) {
            if (tok.getType() != Token.Type.Punctuation && !tok.getText().isEmpty()) {
              lower.add(tok.getText().toLowerCase(TR));
            }
          }
          if (lower.isEmpty()) {
            continue;
          }
          count++;
          seenExactHashes.put(sentenceHash(lower), Boolean.TRUE);
          addShingles(shingles4(lower), excludedShingles);
        }
      }
    }
    return count;
  }

  private static long fnvMix(long h, String s, long sep) {
    for (int i = 0; i < s.length(); i++) {
      h = (h ^ s.charAt(i)) * FNV_PRIME;
    }
    return (h ^ sep) * FNV_PRIME;
  }

  private static long sentenceHash(List<String> lowerWords) {
    long h = FNV_OFFSET;
    for (String w : lowerWords) {
      h = fnvMix(h, w, 0xFFL);
    }
    return h;
  }

  private static long[] shingles4(List<String> lowerWords) {
    int n = lowerWords.size();
    int count = Math.max(1, n - 3);
    long[] out = new long[count];
    for (int i = 0; i < count; i++) {
      long h = FNV_OFFSET;
      int end = Math.min(n, i + 4);
      for (int j = i; j < end; j++) {
        h = fnvMix(h, lowerWords.get(j), 0x7FL);
      }
      out[i] = h;
    }
    return out;
  }

  private static void addShingles(long[] shingles, Set<Long> target) {
    for (long sh : shingles) {
      target.add(sh);
    }
  }

  private static int markShingleLeaks(List<Candidate> all, BitSet used, Set<Long> excluded) {
    if (excluded.isEmpty()) {
      return 0;
    }
    int blocked = 0;
    for (Candidate c : all) {
      if (used.get(c.id)) {
        continue;
      }
      int shared = 0;
      for (long sh : c.shingles) {
        if (excluded.contains(sh)) {
          shared++;
          if (shared >= 2 || shared * 2 >= c.shingles.length) {
            used.set(c.id);
            blocked++;
            break;
          }
        }
      }
    }
    return blocked;
  }

  private static boolean isNearDuplicate(long[] shingles, Set<Long> used) {
    if (shingles.length == 0) {
      return false;
    }
    int threshold = Math.max(2, (shingles.length + 1) / 2);
    int shared = 0;
    for (long sh : shingles) {
      if (used.contains(sh) && ++shared >= threshold) {
        return true;
      }
    }
    return false;
  }

  private static boolean isCleanTurkishChars(String line) {
    for (int i = 0; i < line.length(); i++) {
      char ch = line.charAt(i);
      if (Character.isSurrogate(ch)) {
        return false;
      }
      if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
          || (ch >= '0' && ch <= '9') || ch == ' ') {
        continue;
      }
      switch (ch) {
        case 'ç', 'Ç', 'ğ', 'Ğ', 'ı', 'İ', 'ö', 'Ö', 'ş', 'Ş', 'ü', 'Ü',
            'â', 'Â', 'î', 'Î', 'û', 'Û',
            '.', ',', ';', ':', '?', '!', '\'', '-', '%', '/' -> {}
        default -> {
          return false;
        }
      }
    }
    return true;
  }

  private static void writeSlices(Path dir, String prefix, List<List<Candidate>> slices)
      throws IOException {
    Files.createDirectories(dir);
    for (int i = 0; i < slices.size(); i++) {
      Path file = dir.resolve(String.format(Locale.ROOT, "%s_%03d.txt", prefix, i + 1));
      try (BufferedWriter w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
        for (Candidate c : slices.get(i)) {
          w.write(c.text);
          w.newLine();
        }
      }
    }
  }

  private static int[] countCoverage(List<List<Candidate>> slices, int numSigs, int numLemmas) {
    BitSet sigs = new BitSet(numSigs);
    BitSet lemmas = new BitSet(numLemmas);
    for (List<Candidate> slice : slices) {
      for (Candidate c : slice) {
        for (int s : c.sigIds) {
          sigs.set(s);
        }
        for (int l : c.lemmaIds) {
          lemmas.set(l);
        }
      }
    }
    return new int[] {sigs.cardinality(), lemmas.cardinality()};
  }

  private void writeSummary(
      Path path, int domainFiles, int extFirewallSents, int extBlocked, int testBlocked,
      int poolSize, int numSigs, int numLemmas,
      int testSliceCount, int testTotal, int[] testCov,
      int trainSliceCount, int trainTotal, int[] trainCov, long elapsedMs) throws IOException {
    if (path.getParent() != null) {
      Files.createDirectories(path.getParent());
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("created_at", Instant.now().toString());
    out.put("domain_files", domainFiles);
    out.put("candidate_pool_size", poolSize);
    out.put("pool_unique_signatures", numSigs);
    out.put("pool_unique_lemma_pairs", numLemmas);
    out.put("external_firewall_sentences", extFirewallSents);
    out.put("blocked_by_external_firewall", extBlocked);
    out.put("blocked_by_test_firewall", testBlocked);
    out.put("test_slices", testSliceCount);
    out.put("test_sentences", testTotal);
    out.put("test_unique_signatures", testCov[0]);
    out.put("test_unique_lemma_pairs", testCov[1]);
    out.put("train_slices", trainSliceCount);
    out.put("train_sentences", trainTotal);
    out.put("train_unique_signatures", trainCov[0]);
    out.put("train_unique_lemma_pairs", trainCov[1]);
    out.put("elapsed_seconds", Math.round(elapsedMs / 100.0) / 10.0);
    Files.writeString(path,
        new GsonBuilder().setPrettyPrinting().create().toJson(out) + "\n", StandardCharsets.UTF_8);
  }
}
