#!/usr/bin/env python3
"""Unit tests for training/dependency/salvage_trees_batch.py (stdlib-only)."""

import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import salvage_trees_batch as stb  # noqa: E402


def _sample_record() -> dict:
    """8-token BOUN example: 'Kurul raporu dün akşam oybirliğiyle kabul etti.'"""
    return {
        "sentence_id": "s_0001",
        "text": "Kurul raporu dün akşam oybirliğiyle kabul etti.",
        "mwt_spans": [],
        "tokens": [
            {"id": 1, "form": "Kurul", "lemma": "kurul", "upos": "NOUN", "xpos": "_", "feats": "Case=Nom", "misc": "_", "head": 7, "deprel": "nsubj", "uncertain": False},
            {"id": 2, "form": "raporu", "lemma": "rapor", "upos": "NOUN", "xpos": "_", "feats": "Case=Acc", "misc": "_", "head": 6, "deprel": "obj", "uncertain": True, "alt_head": 7, "alt_deprel": "obj"},
            {"id": 3, "form": "dün", "lemma": "dün", "upos": "NOUN", "xpos": "_", "feats": "Case=Nom", "misc": "_", "head": 4, "deprel": "nmod", "uncertain": False},
            {"id": 4, "form": "akşam", "lemma": "akşam", "upos": "NOUN", "xpos": "_", "feats": "Case=Nom", "misc": "_", "head": 7, "deprel": "obl", "uncertain": False},
            {"id": 5, "form": "oybirliğiyle", "lemma": "oybirliği", "upos": "NOUN", "xpos": "_", "feats": "Case=Ins", "misc": "_", "head": 7, "deprel": "obl", "uncertain": False},
            {"id": 6, "form": "kabul", "lemma": "kabul", "upos": "NOUN", "xpos": "_", "feats": "Case=Nom", "misc": "_", "head": 7, "deprel": "obj", "uncertain": True, "alt_head": 7, "alt_deprel": "compound:lvc"},
            {"id": 7, "form": "etti", "lemma": "et", "upos": "VERB", "xpos": "_", "feats": "Tense=Past", "misc": "SpaceAfter=No", "head": 0, "deprel": "root", "uncertain": False},
            {"id": 8, "form": ".", "lemma": ".", "upos": "PUNCT", "xpos": "Stop", "feats": "_", "misc": "_", "head": 7, "deprel": "punct", "uncertain": False},
        ],
    }


def _mwt_record() -> dict:
    """Split bound copula MWT: 'Toplantı dün akşam İstanbul'daydı.'"""
    return {
        "sentence_id": "s_mwt",
        "text": "Toplantı dün akşam İstanbul'daydı.",
        "mwt_spans": [{"start_id": 4, "end_id": 5, "form": "İstanbul'daydı", "misc": "SpaceAfter=No"}],
        "tokens": [
            {"id": 1, "form": "Toplantı", "lemma": "toplantı", "upos": "NOUN", "xpos": "_", "feats": "Case=Nom", "misc": "_", "head": 4, "deprel": "nsubj"},
            {"id": 2, "form": "dün", "lemma": "dün", "upos": "NOUN", "xpos": "_", "feats": "Case=Nom", "misc": "_", "head": 3, "deprel": "nmod"},
            {"id": 3, "form": "akşam", "lemma": "akşam", "upos": "NOUN", "xpos": "_", "feats": "Case=Nom", "misc": "_", "head": 4, "deprel": "obl"},
            {"id": 4, "form": "İstanbul'da", "lemma": "İstanbul", "upos": "PROPN", "xpos": "_", "feats": "Case=Loc", "misc": "_", "head": 0, "deprel": "root"},
            {"id": 5, "form": "ydı", "lemma": "i", "upos": "AUX", "xpos": "_", "feats": "Tense=Past", "misc": "_", "head": 4, "deprel": "cop"},
            {"id": 6, "form": ".", "lemma": ".", "upos": "PUNCT", "xpos": "Stop", "feats": "_", "misc": "_", "head": 4, "deprel": "punct"},
        ],
    }


class TestValidators(unittest.TestCase):
    def test_valid_accept_and_two_edit_patch(self) -> None:
        rec = _sample_record()
        res_acc = stb.validate_and_apply_patches(rec, "ACCEPT", [])
        self.assertEqual(res_acc["verdict"], "ACCEPT")
        self.assertIsNone(res_acc["reject_reason"])

        res_patch = stb.validate_and_apply_patches(
            rec,
            "PATCH",
            [
                {"id": 2, "head": 7, "deprel": "obj"},
                {"id": 6, "head": 7, "deprel": "compound:lvc"},
            ],
        )
        self.assertEqual(res_patch["verdict"], "PATCH")
        self.assertEqual(len(res_patch["applied_patches"]), 2)
        self.assertEqual(res_patch["tokens"][1]["head"], 7)
        self.assertEqual(res_patch["tokens"][5]["deprel"], "compound:lvc")
        # Original record untouched
        self.assertEqual(rec["tokens"][1]["head"], 6)

    def test_noop_patch_coerced_to_accept(self) -> None:
        rec = _sample_record()
        res = stb.validate_and_apply_patches(rec, "PATCH", [{"id": 2, "head": 6, "deprel": "obj"}])
        self.assertEqual(res["verdict"], "ACCEPT")
        self.assertEqual(res["applied_patches"], [])

    def test_v1_edit_cap_and_accept_with_patches(self) -> None:
        rec = _sample_record()
        r1 = stb.validate_and_apply_patches(rec, "ACCEPT", [{"id": 2, "head": 7, "deprel": "obj"}])
        self.assertEqual(r1["verdict"], "REJECT")
        self.assertEqual(r1["reject_reason"], "accept_with_patches")

        r2 = stb.validate_and_apply_patches(
            rec,
            "PATCH",
            [
                {"id": 2, "head": 7, "deprel": "obj"},
                {"id": 3, "head": 7, "deprel": "obl"},
                {"id": 6, "head": 7, "deprel": "compound:lvc"},
            ],
        )
        self.assertEqual(r2["verdict"], "REJECT")
        self.assertEqual(r2["reject_reason"], "edit_cap_exceeded")

    def test_v2_bounds_self_loop_and_duplicate_id(self) -> None:
        rec = _sample_record()
        self.assertEqual(
            stb.validate_and_apply_patches(rec, "PATCH", [{"id": 99, "head": 7, "deprel": "obj"}])["reject_reason"],
            "index_out_of_bounds",
        )
        self.assertEqual(
            stb.validate_and_apply_patches(rec, "PATCH", [{"id": 2, "head": 2, "deprel": "obj"}])["reject_reason"],
            "self_loop",
        )
        self.assertEqual(
            stb.validate_and_apply_patches(rec, "PATCH", [{"id": True, "head": 7, "deprel": "obj"}])["reject_reason"],
            "malformed_patch",
        )
        self.assertEqual(
            stb.validate_and_apply_patches(
                rec, "PATCH",
                [{"id": 2, "head": 7, "deprel": "obj"}, {"id": 2, "head": 4, "deprel": "nmod"}],
            )["reject_reason"],
            "duplicate_patch_id",
        )

    def test_v3_label_whitelist_and_root_exclusivity(self) -> None:
        rec = _sample_record()
        r_bad_rel = stb.validate_and_apply_patches(rec, "PATCH", [{"id": 2, "head": 7, "deprel": "dobj"}])
        self.assertEqual(r_bad_rel["verdict"], "REJECT")
        self.assertTrue(r_bad_rel["reject_reason"].startswith("invalid_deprel:"))

        r_root_mismatch = stb.validate_and_apply_patches(rec, "PATCH", [{"id": 2, "head": 0, "deprel": "obj"}])
        self.assertEqual(r_root_mismatch["reject_reason"], "root_exclusivity_violation")

        r_two_roots = stb.validate_and_apply_patches(rec, "PATCH", [{"id": 2, "head": 0, "deprel": "root"}])
        self.assertEqual(r_two_roots["reject_reason"], "root_count:2")

    def test_v4_cycle_detection(self) -> None:
        rec = _sample_record()
        # 3 -> 4 already; make 4 -> 3 creates a 2-cycle
        res = stb.validate_and_apply_patches(rec, "PATCH", [{"id": 4, "head": 3, "deprel": "nmod"}])
        self.assertEqual(res["verdict"], "REJECT")
        self.assertEqual(res["reject_reason"], "cycle_detected")

    def test_v5_punct_leaf_and_function_root(self) -> None:
        rec = _sample_record()
        # Another token pointing to PUNCT (#8) -> rejected
        r_punct_head = stb.validate_and_apply_patches(rec, "PATCH", [{"id": 6, "head": 8, "deprel": "obj"}])
        self.assertEqual(r_punct_head["reject_reason"], "punct_leaf_violation")

        # Copular AUX (#5 ydı) made root -> rejected
        mwt = _mwt_record()
        r_cop_root = stb.validate_and_apply_patches(
            mwt, "PATCH",
            [{"id": 4, "head": 5, "deprel": "obl"}, {"id": 5, "head": 0, "deprel": "root"}],
        )
        self.assertEqual(r_cop_root["verdict"], "REJECT")
        self.assertEqual(r_cop_root["reject_reason"], "copula_aux_root")

    def test_v6_mwt_host_cannot_point_to_bound_copula(self) -> None:
        mwt = _mwt_record()
        # Move root to #1 so #5 is non-root AUX, then make host #4 point to its own bound copula #5
        mwt["tokens"][0]["head"], mwt["tokens"][0]["deprel"] = 0, "root"
        mwt["tokens"][3]["head"], mwt["tokens"][3]["deprel"] = 1, "nmod"
        mwt["tokens"][4]["head"], mwt["tokens"][4]["deprel"] = 1, "cop"
        res = stb.validate_and_apply_patches(mwt, "PATCH", [{"id": 4, "head": 5, "deprel": "nmod"}])
        self.assertEqual(res["verdict"], "REJECT")
        self.assertEqual(res["reject_reason"], "mwt_host_points_to_copula")

    def test_v7_crossing_arc_explosion_guard(self) -> None:
        # 6-token projective chain: 1->2, 2->3, 3->6, 4->6, 5->6, 6->0 (0 crossings)
        rec = {
            "sentence_id": "s_cross",
            "text": "a b c d e f",
            "mwt_spans": [],
            "tokens": [
                {"id": 1, "form": "a", "lemma": "a", "upos": "NOUN", "xpos": "_", "feats": "_", "misc": "_", "head": 6, "deprel": "nsubj"},
                {"id": 2, "form": "b", "lemma": "b", "upos": "NOUN", "xpos": "_", "feats": "_", "misc": "_", "head": 4, "deprel": "nmod"},
                {"id": 3, "form": "c", "lemma": "c", "upos": "NOUN", "xpos": "_", "feats": "_", "misc": "_", "head": 4, "deprel": "nmod"},
                {"id": 4, "form": "d", "lemma": "d", "upos": "NOUN", "xpos": "_", "feats": "_", "misc": "_", "head": 6, "deprel": "obl"},
                {"id": 5, "form": "e", "lemma": "e", "upos": "NOUN", "xpos": "_", "feats": "_", "misc": "_", "head": 6, "deprel": "obj"},
                {"id": 6, "form": "f", "lemma": "f", "upos": "VERB", "xpos": "_", "feats": "_", "misc": "_", "head": 0, "deprel": "root"},
            ],
        }
        # Arcs (2,5) and (3,1) cross multiple arcs: (1,6) stays, (2,5) crosses (3,1),(4,6); (3,1) crosses (2,5) -> check exact count
        # Create >=3 new crossings with 2 edits:
        # Original: (1,6), (2,4), (3,4), (4,6), (5,6) -> 0 crossings
        # Patch: 3->1 (arc 1-3) and 5->2 (arc 2-5):
        #   (1,3) crosses (2,4) and (2,5) = 2
        #   (2,5) crosses (1,3) and (4,6) = 1 new (total 3 crossings!)
        self.assertEqual(stb.count_crossing_arcs({1: 6, 2: 4, 3: 4, 4: 6, 5: 6, 6: 0}), 0)
        self.assertEqual(stb.count_crossing_arcs({1: 6, 2: 4, 3: 1, 4: 6, 5: 2, 6: 0}), 3)
        res = stb.validate_and_apply_patches(
            rec, "PATCH",
            [{"id": 3, "head": 1, "deprel": "nmod"}, {"id": 5, "head": 2, "deprel": "nmod"}],
        )
        self.assertEqual(res["verdict"], "REJECT")
        self.assertEqual(res["reject_reason"], "crossing_arc_explosion")


class TestTiebreakPromptParsingAndCalibration(unittest.TestCase):
    def test_tiebreak_mode_and_response_parsing(self) -> None:
        rec = _sample_record()
        # Keep only token #6 uncertain so auto-tiebreak picks it cleanly
        rec["tokens"][1]["uncertain"] = False
        tb = stb.resolve_tiebreak_item(rec)
        self.assertIsNotNone(tb)
        self.assertEqual(tb["token_id"], 6)
        self.assertEqual(tb["option_a"], {"head": 7, "deprel": "obj"})
        self.assertEqual(tb["option_b"], {"head": 7, "deprel": "compound:lvc"})

        prompt = stb.format_grouped_user_prompt([rec], mode="tiebreak")
        self.assertIn("Disputed token #6 'kabul'", prompt)
        self.assertIn("[B] head=#7 'etti', deprel='compound:lvc'", prompt)

        full_prompt = stb.format_grouped_user_prompt([rec], mode="full")
        self.assertNotIn("[CHECK:", full_prompt)

        parsed = stb.parse_grouped_response('```json\n{"S0": "B"}\n```', 1, mode="tiebreak")
        self.assertEqual(parsed, {0: "B"})

        applied = stb._apply_raw_item(rec, parsed[0], mode="tiebreak", max_edits=2)
        self.assertEqual(applied["verdict"], "TIEBREAK")
        self.assertEqual(applied["tokens"][5]["deprel"], "compound:lvc")

        self.assertEqual(
            stb._apply_raw_item(rec, None, mode="full", max_edits=2)["reject_reason"],
            "missing_or_malformed_response",
        )
        self.assertEqual(
            stb._apply_raw_item(rec, "REJECT", mode="tiebreak", max_edits=2)["reject_reason"],
            "llm_reject",
        )
        self.assertEqual(
            stb._apply_raw_item(rec, "C", mode="tiebreak", max_edits=2)["reject_reason"],
            "missing_or_malformed_response",
        )

    def test_calibration_scoring_and_conllu_roundtrip(self) -> None:
        orig = _sample_record()
        gold = _sample_record()
        gold["tokens"][1]["head"] = 7  # raporu -> etti (obj)
        gold["tokens"][5]["deprel"] = "compound:lvc"  # kabul -> etti (compound:lvc)

        patched = stb.validate_and_apply_patches(
            orig, "PATCH",
            [{"id": 2, "head": 7, "deprel": "obj"}, {"id": 6, "head": 7, "deprel": "compound:lvc"}],
        )
        salvaged_rec = dict(orig, **patched, llm_usage={"promptTokenCount": 5000, "cachedContentTokenCount": 4500, "thoughtsTokenCount": 400})

        report = stb.score_calibration([orig], [salvaged_rec], [gold])
        self.assertEqual(report["salvage_rate_pct"], 100.0)
        self.assertEqual(report["post_salvage_content_las_pct"], 100.0)
        # Raw had 5/7 content tokens right (71.43%); patched has 7/7 (100.0%) -> +28.57 LAS
        self.assertAlmostEqual(report["net_patch_delta_las"], 28.57, places=2)
        self.assertEqual(report["false_damage_rate_pct"], 0.0)
        self.assertTrue(report["all_gates_pass"])
        self.assertEqual(report["usage"]["cache_hit_pct"], 90.0)

        # CoNLL-U export round-trip with MWT span and REJECT skipping
        mwt = _mwt_record()
        mwt_acc = dict(mwt, verdict="ACCEPT")
        mwt_rej = dict(mwt, sentence_id="s_rej", verdict="REJECT")
        with tempfile.TemporaryDirectory() as td:
            out_path = Path(td) / "platinum_salvaged.conllu"
            written = stb.write_platinum_conllu(out_path, [salvaged_rec, mwt_acc, mwt_rej])
            self.assertEqual(written, 2)
            text = out_path.read_text(encoding="utf-8")
            self.assertIn("# salvage_verdict = PATCH", text)
            self.assertIn("4-5\tİstanbul'daydı\t_", text)
            self.assertNotIn("s_rej", text)
            reloaded = stb.read_conllu(out_path)
            self.assertEqual(len(reloaded), 2)
            self.assertEqual(len(reloaded[1]["mwt_spans"]), 1)

    def test_static_reference_selection_is_deterministic(self) -> None:
        s1 = _sample_record()
        s1["tokens"][5]["deprel"] = "compound:lvc"
        s2 = _mwt_record()
        refs1 = stb.select_static_reference_trees([s1, s2], count=2)
        refs2 = stb.select_static_reference_trees([s1, s2], count=2)
        self.assertEqual([r["sentence_id"] for r in refs1], [r["sentence_id"] for r in refs2])
        sys_txt = stb.build_system_instruction("RUBRIC", "full", refs1)
        self.assertIn("[REF0]", sys_txt)
        self.assertIn("RUBRIC", sys_txt)


if __name__ == "__main__":
    unittest.main()
