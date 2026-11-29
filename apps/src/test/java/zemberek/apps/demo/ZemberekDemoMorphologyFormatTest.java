package zemberek.apps.demo;

import com.sun.net.httpserver.HttpServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import zemberek.apps.demo.ZemberekDemoServer.MorphExportDto;
import zemberek.apps.demo.ZemberekDemoServer.MorphFormatMeta;
import zemberek.apps.demo.ZemberekDemoServer.MorphFormatValueDto;
import zemberek.apps.demo.ZemberekDemoServer.MorphRequest;
import zemberek.apps.demo.ZemberekDemoServer.MorphResponse;
import zemberek.apps.demo.ZemberekDemoServer.MorphWordDto;
import zemberek.morphology.TurkishMorphology;

public class ZemberekDemoMorphologyFormatTest {

  private static ZemberekDemoServer server;

  @BeforeClass
  public static void setUpClass() {
    TurkishMorphology morphology = TurkishMorphology.createWithDefaults();
    server = new ZemberekDemoServer(morphology, null, null);
  }

  @Test
  public void testDefaultFallbackWhenFormatsNullOrEmpty() {
    MorphResponse res =
        server.runMorphology(new MorphRequest("Kitaplarımızdan birini okudu.", null));
    Assert.assertEquals(List.of("zemberek"), res.selectedFormats());
    Assert.assertEquals(1, res.sentenceCount());
    Assert.assertEquals(4, res.tokenCount());
    Assert.assertEquals(1, res.exports().size());

    MorphWordDto w0 = res.words().get(0);
    Assert.assertEquals("Kitaplarımızdan", w0.surface());
    Assert.assertEquals("kitap", w0.lemma());
    Assert.assertEquals(1, w0.formats().size());
    Assert.assertEquals("zemberek", w0.formats().get(0).id());
    Assert.assertEquals(w0.bestFormatted(), w0.formats().get(0).best());
  }

  @Test
  public void testMultipleFormatsSimultaneouslyAndMwtExport() {
    List<String> requested =
        List.of(
            "zemberek",
            "oflazer_metu",
            "starlang_upper",
            "conllu_boun",
            "apertium",
            "unimorph",
            "canonical_surface",
            "leipzig");

    MorphResponse res =
        server.runMorphology(
            new MorphRequest("Dün İstanbul'daydı ama kitaplarımızdan aldı.", requested));

    Assert.assertEquals(requested, res.selectedFormats());
    Assert.assertEquals(requested.size(), res.exports().size());
    Assert.assertTrue(res.words().size() >= 5);

    MorphWordDto kitapWord =
        res.words().stream()
            .filter(w -> w.surface().equals("kitaplarımızdan"))
            .findFirst()
            .orElseThrow();

    Map<String, MorphFormatValueDto> byId =
        kitapWord.formats().stream()
            .collect(Collectors.toMap(MorphFormatValueDto::id, f -> f));

    Assert.assertEquals(
        "[kitap:Noun] kitap:Noun+lar:A3pl+ımız:P1pl+dan:Abl", byId.get("zemberek").best());
    Assert.assertEquals(
        "kitap+Noun+A3pl+P1pl+Abl", byId.get("oflazer_metu").best());
    Assert.assertEquals(
        "kitap+NOUN+A3PL+P1PL+ABL", byId.get("starlang_upper").best());
    Assert.assertTrue(
        byId.get("conllu_boun").best().startsWith("kitap\tNOUN\t_\tCase=Abl|"));
    Assert.assertEquals(
        "kitap<n><pl><px1pl><abl>", byId.get("apertium").best());
    Assert.assertEquals(
        "kitap\tkitaplarımızdan\tN;ABL;PL;PSS1P", byId.get("unimorph").best());
    Assert.assertEquals(
        "kitap lar ımız dan", byId.get("canonical_surface").best());
    Assert.assertEquals(
        "kitap-lar-ımız-dan\tkitap-PL-POSS.1PL-ABL", byId.get("leipzig").best());

    Map<String, MorphExportDto> exportById =
        res.exports().stream().collect(Collectors.toMap(MorphExportDto::id, e -> e));

    // CoNLL-U sentence export must include autonomous MWT split for İstanbul'daydı (2-3)
    String conlluOut = exportById.get("conllu_boun").content();
    Assert.assertTrue(conlluOut.contains("# sent_id = 1"));
    Assert.assertTrue(conlluOut.contains("2-3\tİstanbul'daydı\t_"));
    Assert.assertTrue(conlluOut.contains("\tİstanbul'da\t"));

    // Apertium export must emit ^surface/analysis$ stream
    String apertiumOut = exportById.get("apertium").content();
    Assert.assertTrue(apertiumOut.contains("^kitaplarımızdan/kitap<n><pl><px1pl><abl>$"));
  }

  @Test
  public void testAllRegisteredFormatsHandleUnknownAndPunctuationSafely() {
    List<String> allIds =
        ZemberekDemoServer.morphFormatMetadata().stream().map(MorphFormatMeta::id).toList();
    Assert.assertEquals(
        List.of(
            "zemberek",
            "zemberek_lexical",
            "oflazer_metu",
            "oflazer_94",
            "sak_2008",
            "starlang_upper",
            "conllu_boun",
            "conllu_imst",
            "apertium",
            "unimorph",
            "canonical_surface",
            "leipzig"),
        allIds);

    MorphResponse res =
        server.runMorphology(
            new MorphRequest("Prof. Dr. Fethi Bey 2026'da qwzxvbnm inceledi!", allIds));
    Assert.assertEquals(12, res.selectedFormats().size());
    Assert.assertEquals(12, res.exports().size());

    MorphWordDto unkWord =
        res.words().stream()
            .filter(w -> w.surface().equals("qwzxvbnm"))
            .findFirst()
            .orElseThrow();
    Assert.assertTrue(unkWord.unknown());
    Assert.assertEquals(12, unkWord.formats().size());
    for (MorphFormatValueDto fv : unkWord.formats()) {
      Assert.assertNotNull(fv.best());
      Assert.assertFalse(fv.best().isEmpty());
    }
  }

  @Test
  public void testHttpJsonRoundTripWithMultipleFormats() throws Exception {
    HttpServer http = server.start("127.0.0.1", 0);
    try {
      int port = http.getAddress().getPort();
      HttpClient client = HttpClient.newHttpClient();

      HttpResponse<String> infoResp =
          client.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/info"))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      Assert.assertEquals(200, infoResp.statusCode());
      Assert.assertTrue(infoResp.body().contains("\"morphFormats\""));
      Assert.assertTrue(infoResp.body().contains("\"oflazer_metu\""));

      String reqBody =
          "{\"text\":\"Kitaplarımızdan aldı.\",\"formats\":[\"zemberek\",\"oflazer_metu\",\"conllu_boun\",\"apertium\"]}";
      HttpResponse<String> morphResp =
          client.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/morphology"))
                  .header("Content-Type", "application/json")
                  .POST(HttpRequest.BodyPublishers.ofString(reqBody))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      Assert.assertEquals("Unexpected status: " + morphResp.body(), 200, morphResp.statusCode());
      Assert.assertTrue(morphResp.body().contains("kitap+Noun+A3pl+P1pl+Abl"));
      Assert.assertTrue(morphResp.body().contains("kitap<n><pl><px1pl><abl>"));
      Assert.assertTrue(morphResp.body().contains("# sent_id = 1"));
    } finally {
      http.stop(0);
    }
  }
}
