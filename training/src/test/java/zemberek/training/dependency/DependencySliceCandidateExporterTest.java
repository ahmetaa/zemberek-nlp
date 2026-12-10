package zemberek.training.dependency;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import zemberek.dependency.BiaffineDependencyModel.ParseDiagnostics;
import zemberek.dependency.BiaffineDependencyModel.TokenDiagnostic;
import zemberek.dependency.DependencyTree;
import zemberek.morphology.analysis.format.ConlluMwtSpan;
import zemberek.morphology.analysis.format.ConlluSentence;
import zemberek.morphology.analysis.format.ConlluToken;
import zemberek.training.dependency.DependencySliceCandidateExporter.EvaluatedSentence;
import zemberek.training.dependency.DependencySliceCandidateExporter.SentenceRecord;

public class DependencySliceCandidateExporterTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void lengthAndPredicateGateFiltersTitlesAndBoundsLength() {
    // Isolated 6-token NP title (no VERB, AUX, or var/yok/değil) -> rejected
    ConlluSentence title = sentenceOf(
        tok(1, "Büyük", "büyük", "ADJ", "_"),
        tok(2, "ekonomi", "ekonomi", "NOUN", "Case=Nom"),
        tok(3, "ve", "ve", "CCONJ", "_"),
        tok(4, "finans", "finans", "NOUN", "Case=Nom"),
        tok(5, "raporu", "rapor", "NOUN", "Case=Nom"),
        tok(6, "özeti", "özet", "NOUN", "Case=Nom"));
    Assert.assertFalse(DependencySliceCandidateExporter.passesLengthAndPredicateGate(title, 6, 16));

    // Too short (5 tokens with VERB) -> rejected
    ConlluSentence shortSent = sentenceOf(
        tok(1, "Ali", "Ali", "PROPN", "Case=Nom"),
        tok(2, "dün", "dün", "NOUN", "Case=Nom"),
        tok(3, "eve", "ev", "NOUN", "Case=Dat"),
        tok(4, "geldi", "gel", "VERB", "Tense=Past"),
        tok(5, ".", ".", "PUNCT", "_"));
    Assert.assertFalse(DependencySliceCandidateExporter.passesLengthAndPredicateGate(shortSent, 6, 16));

    // 6-token sentence with existential 'var' -> accepted
    ConlluSentence existential = sentenceOf(
        tok(1, "Bu", "bu", "DET", "_"),
        tok(2, "odada", "oda", "NOUN", "Case=Loc"),
        tok(3, "eski", "eski", "ADJ", "_"),
        tok(4, "bir", "bir", "DET", "_"),
        tok(5, "masa", "masa", "NOUN", "Case=Nom"),
        tok(6, "var", "var", "ADJ", "_"));
    Assert.assertTrue(DependencySliceCandidateExporter.passesLengthAndPredicateGate(existential, 6, 16));

    // 6-token sentence with AUX copula -> accepted
    ConlluSentence copular = sentenceOf(
        tok(1, "Hava", "hava", "NOUN", "Case=Nom"),
        tok(2, "bugün", "bugün", "NOUN", "Case=Nom"),
        tok(3, "çok", "çok", "ADV", "_"),
        tok(4, "güzel", "güzel", "ADJ", "_"),
        tok(5, "ydi", "i", "AUX", "Tense=Past"),
        tok(6, ".", ".", "PUNCT", "_"));
    Assert.assertTrue(DependencySliceCandidateExporter.passesLengthAndPredicateGate(copular, 6, 16));
  }

  @Test
  public void hardPhenomenonDetectsMwtAdpAccP3sgAndApostrophePropn() {
    ConlluSentence plain = sentenceOf(
        tok(1, "Ali", "Ali", "PROPN", "Case=Nom"),
        tok(2, "hızlı", "hızlı", "ADJ", "_"),
        tok(3, "koştu", "koş", "VERB", "Tense=Past"));
    Assert.assertFalse(DependencySliceCandidateExporter.hasHardPhenomenon(plain));

    ConlluSentence withMwt = new ConlluSentence(
        "s1", "Evdeydi.",
        List.of(
            tok(1, "Evde", "ev", "NOUN", "Case=Loc"),
            tok(2, "ydi", "i", "AUX", "Tense=Past")),
        List.of(new ConlluMwtSpan(1, 2, "Evdeydi", "_", 0)));
    Assert.assertTrue(DependencySliceCandidateExporter.hasHardPhenomenon(withMwt));

    Assert.assertTrue(DependencySliceCandidateExporter.hasHardPhenomenon(
        sentenceOf(tok(1, "için", "için", "ADP", "_"))));
    Assert.assertTrue(DependencySliceCandidateExporter.hasHardPhenomenon(
        sentenceOf(tok(1, "Ankara'da", "Ankara", "PROPN", "Case=Loc"))));
    Assert.assertTrue(DependencySliceCandidateExporter.hasHardPhenomenon(
        sentenceOf(tok(1, "raporu", "rapor", "NOUN", "Case=Acc|Number=Sing"))));
    Assert.assertTrue(DependencySliceCandidateExporter.hasHardPhenomenon(
        sentenceOf(tok(1, "kapısı", "kapı", "NOUN", "Case=Nom|Number[psor]=Sing|Person[psor]=3"))));
  }

  @Test
  public void selectRecordsAppliesSweetSpotHardStratumCapAndOrder() {
    List<EvaluatedSentence> pool = new ArrayList<>();
    // 12 uncertain sweet-spot sentences -> with ratio 0.15, floor(12 * 0.15 / 0.85) = 2 hard allowed
    for (int i = 1; i <= 12; i++) {
      pool.add(dummyEvaluated(i * 2, "u" + i, 0.72f, 2, false));
    }
    // 4 eligible hard high-margin sentences (strided pick of 2 -> indices 0 and 2: h1, h3)
    pool.add(dummyEvaluated(1, "h1", 0.90f, 0, true));
    pool.add(dummyEvaluated(3, "h2", 0.91f, 1, true));
    pool.add(dummyEvaluated(5, "h3", 0.92f, 2, true));
    pool.add(dummyEvaluated(7, "h4", 0.92f, 0, true));
    // Hard high-margin sentence with too many uncertain tokens (> 3) -> dropped
    pool.add(dummyEvaluated(9, "drop_hard_too_unc", 0.91f, 5, true));
    // Non-hard high-margin, too-low conf, too-high conf, too-many uncertain, zero uncertain -> dropped
    pool.add(dummyEvaluated(30, "drop_easy_plain", 0.90f, 0, false));
    pool.add(dummyEvaluated(31, "drop_broken", 0.35f, 2, true));
    pool.add(dummyEvaluated(32, "drop_too_high", 0.96f, 0, true));
    pool.add(dummyEvaluated(33, "drop_too_many_unc", 0.70f, 4, true));
    pool.add(dummyEvaluated(34, "drop_zero_unc", 0.70f, 0, true));

    List<SentenceRecord> kept = DependencySliceCandidateExporter.selectRecords(
        pool, 0.48f, 0.88f, 0.93f, 1, 3, 0.15f, 1.35f, false);

    Assert.assertEquals(14, kept.size());
    // Strided pick selects h1 (order 1) and h3 (order 5), preserving input order with u1..u12
    Assert.assertEquals("h1", kept.get(0).sentence_id());
    Assert.assertEquals("hard_high_margin", kept.get(0).stratum());
    Assert.assertEquals("u1", kept.get(1).sentence_id());
    Assert.assertEquals("u2", kept.get(2).sentence_id());
    Assert.assertEquals("h3", kept.get(3).sentence_id());
    Assert.assertEquals("hard_high_margin", kept.get(3).stratum());
    Assert.assertTrue(kept.stream().noneMatch(r -> "drop_hard_too_unc".equals(r.sentence_id())));

    // noFilter keeps all records
    List<SentenceRecord> all = DependencySliceCandidateExporter.selectRecords(
        pool, 0.48f, 0.88f, 0.93f, 1, 3, 0.15f, 1.35f, true);
    Assert.assertEquals(pool.size(), all.size());
    Assert.assertTrue(all.stream().allMatch(r -> "all".equals(r.stratum())));
  }

  @Test(expected = IllegalArgumentException.class)
  public void rejectsInvalidPoolName() throws Exception {
    DependencySliceCandidateExporter exporter = new DependencySliceCandidateExporter();
    exporter.slicesDir = tmp.newFolder("slices").toPath();
    exporter.outputDir = tmp.newFolder("out").toPath();
    exporter.pool = "dev";
    exporter.run();
  }

  @Test
  public void endToEndExportFromRawSliceAndConlluStripsGoldHeadsAndPreservesMwts() throws Exception {
    Path sliceTxt = tmp.newFile("sample_slice.txt").toPath();
    Files.writeString(sliceTxt,
        "Kurul raporu dün akşam oybirliğiyle kabul etti.\n"
            + "Toplantı dün akşam I\u0307stanbul'daydı.\n",
        StandardCharsets.UTF_8);

    Path outDir = tmp.newFolder("out_txt").toPath();
    DependencySliceCandidateExporter exporter = new DependencySliceCandidateExporter();
    exporter.inputFile = sliceTxt;
    exporter.outputDir = outDir;
    exporter.noFilter = true;
    exporter.threads = 1;
    exporter.run();

    Path jsonl = outDir.resolve("sample_slice_dep_candidates.jsonl");
    List<String> lines = Files.readAllLines(jsonl, StandardCharsets.UTF_8);
    Assert.assertEquals(2, lines.size());

    JsonObject s1 = JsonParser.parseString(lines.get(0)).getAsJsonObject();
    Assert.assertEquals("sample_slice_s0001", s1.get("sentence_id").getAsString());
    JsonArray toks1 = s1.getAsJsonArray("tokens");
    Assert.assertEquals(8, toks1.size());
    for (JsonElement el : toks1) {
      JsonObject t = el.getAsJsonObject();
      boolean unc = t.get("uncertain").getAsBoolean();
      if (unc) {
        Assert.assertTrue(t.has("alt_head") && t.has("alt_deprel"));
      } else {
        Assert.assertFalse(t.has("alt_head"));
        Assert.assertFalse(t.has("alt_deprel"));
      }
    }

    // Second sentence has NFD 'I\u0307' normalized to NFC 'İ' and split bound copula MWT
    JsonObject s2 = JsonParser.parseString(lines.get(1)).getAsJsonObject();
    Assert.assertEquals("Toplantı dün akşam İstanbul'daydı.", s2.get("text").getAsString());
    Assert.assertTrue("Expected MWT span for İstanbul'daydı",
        s2.getAsJsonArray("mwt_spans").size() >= 1);

    // Verify --conlluInput preserves sent_id/MWTs and overwrites bogus gold heads with Zemberek parse
    Path conllu = tmp.newFile("calib.conllu").toPath();
    Files.writeString(conllu,
        "# sent_id = boun_dev_1\n"
            + "# text = Kurul raporu dün akşam oybirliğiyle kabul etti.\n"
            + "1\tKurul\tkurul\tNOUN\t_\tCase=Nom|Number=Sing|Person=3\t2\tdep\t_\t_\n"
            + "2\trapori\trapor\tNOUN\t_\tCase=Acc|Number=Sing|Person=3\t3\tdep\t_\t_\n"
            + "3\tdün\tdün\tNOUN\t_\tCase=Nom|Number=Sing|Person=3\t4\tdep\t_\t_\n"
            + "4\takşam\takşam\tNOUN\t_\tCase=Nom|Number=Sing|Person=3\t5\tdep\t_\t_\n"
            + "5\toybirliğiyle\toybirliği\tNOUN\t_\tCase=Ins|Number=Sing|Person=3\t6\tdep\t_\t_\n"
            + "6\tkabul\tkabul\tNOUN\t_\tCase=Nom|Number=Sing|Person=3\t7\tdep\t_\t_\n"
            + "7\tetti\tet\tVERB\t_\tAspect=Perf|Mood=Ind|Number=Sing|Person=3|Polarity=Pos|Tense=Past\t0\troot\t_\tSpaceAfter=No\n"
            + "8\t.\t.\tPUNCT\tStop\t_\t1\tpunct\t_\t_\n\n",
        StandardCharsets.UTF_8);

    Path outConlluDir = tmp.newFolder("out_conllu").toPath();
    DependencySliceCandidateExporter conlluExp = new DependencySliceCandidateExporter();
    conlluExp.conlluInput = conllu;
    conlluExp.outputDir = outConlluDir;
    conlluExp.noFilter = true;
    conlluExp.threads = 1;
    conlluExp.run();

    List<String> cLines = Files.readAllLines(
        outConlluDir.resolve("calib_dep_candidates.jsonl"), StandardCharsets.UTF_8);
    Assert.assertEquals(1, cLines.size());
    JsonObject cs = JsonParser.parseString(cLines.get(0)).getAsJsonObject();
    Assert.assertEquals("boun_dev_1", cs.get("sentence_id").getAsString());
    JsonArray cToks = cs.getAsJsonArray("tokens");
    // Token 1 ("Kurul") had bogus gold head=2/dep; model must predict a real relation (not bogus head=2/dep)
    JsonObject t1 = cToks.get(0).getAsJsonObject();
    Assert.assertNotEquals("dep", t1.get("deprel").getAsString());
    // SpaceAfter=No preserved on token 7
    Assert.assertEquals("SpaceAfter=No", cToks.get(6).getAsJsonObject().get("misc").getAsString());
  }

  private static ConlluToken tok(int id, String form, String lemma, String upos, String feats) {
    return new ConlluToken(id, form, lemma, upos, "_", feats, 0, "root", "_", "_", id - 1);
  }

  private static ConlluSentence sentenceOf(ConlluToken... tokens) {
    return new ConlluSentence("s", "text", List.of(tokens), List.of());
  }

  private static EvaluatedSentence dummyEvaluated(
      int order, String id, float meanConf, int uncertainCount, boolean hard) {
    ConlluToken t1 = new ConlluToken(1, "Ali", "Ali", "PROPN", "_", "Case=Nom", 2, "nsubj", "_", "_", 0);
    ConlluToken t2 = new ConlluToken(2, "geldi", "gel", "VERB", "_", "Tense=Past", 0, "root", "_", "_", 1);
    ConlluSentence sent = new ConlluSentence(id, "Ali geldi", List.of(t1, t2), List.of());
    TokenDiagnostic d1 = new TokenDiagnostic(
        1, 2, "nsubj", meanConf, meanConf, meanConf,
        uncertainCount > 0 ? 0.5f : 3.0f, 3.0f, 0, "root", "obj");
    TokenDiagnostic d2 = new TokenDiagnostic(
        2, 0, "root", meanConf, 1.0f, meanConf,
        3.0f, Float.POSITIVE_INFINITY, 1, "acl", null);
    ParseDiagnostics diag = new ParseDiagnostics(new DependencyTree(sent), List.of(d1, d2));
    return new EvaluatedSentence(order, id, "Ali geldi", diag, meanConf, uncertainCount, hard);
  }
}
