"""합성 데이터 생성기 검사: python -m unittest discover -s train (표준 라이브러리만)"""
import random
import tempfile
import unittest
from pathlib import Path

import gen_synth as g

# 엔진 검사용 작은 템플릿(학습에는 쓰지 않음)
FIXTURE = """
## agent_cue
{N} 고객님<이세요?|>
## self_intro
저는 {N}{이에요|예요}
## weak
{REL} {N}{이랑|랑} 왔어요
## bare
{N} {DIG}
## given
{G}{아|야} 가자
## spelled
{SP} {SUR} {HINT}
## multi
{N}{과|와} {N2}
## dialog
이름이요 {N}
## negative
{PLACE} 지점 {WORD} {PRODUCT} {BANK} {INTENT} {ROLE}
## list:REL
동생
## list:ROLE
대리인
## list:PLACE
가나동
## list:PRODUCT
적금
## list:BANK
가나은행
## list:INTENT
해지
## list:WORD
조건
## hints
김=쇠 금
"""


def nm_surnames():
    return g.resource_words('surnames.txt')


def fixture():
    p = Path(tempfile.mkdtemp()) / 'templates.txt'
    p.write_text(FIXTURE, encoding='utf-8')
    return g.load_templates(p)


def make(sections, lists, hints, n, dev=False, seed=11, banned=None):
    rnd = random.Random(seed)
    banned = g.eval_names() if banned is None else banned
    nm = g.Names(rnd, banned, g.split_keep(dev))
    return g.generate(n, rnd, nm, sections, lists, hints, 0.3, {b for b in banned if len(b) >= 3}, g.eval_shapes())


class EngineTest(unittest.TestCase):

    def setUp(self):
        self.sections, self.lists, self.hints = fixture()

    def test_josa_follows_final_consonant(self):
        self.assertEqual('이에요', g.josa('김태양', '이에요', '예요'))
        self.assertEqual('예요', g.josa('이하나', '이에요', '예요'))
        rnd = random.Random(1)
        nm = g.Names(rnd, set(), lambda n: True)
        for _ in range(200):
            ex = g.render('저는 {N}{이에요|예요}', rnd, nm, self.lists, self.hints)
            name = ex['names'][0]
            self.assertEqual('저는 ' + name + ('이에요' if g.has_final(name[-1]) else '예요'), ex['text'])

    def test_span_text_is_exactly_the_inserted_name(self):
        for r in make(self.sections, self.lists, self.hints, 2000):
            g.check(r)  # 스팬 글자 == 넣은 이름(조사 미포함)

    def test_spelled_and_surname_hint(self):
        rnd = random.Random(2)
        nm = g.Names(rnd, set(), lambda n: True)
        for _ in range(100):
            ex = g.render('{SP} {SUR}', rnd, nm, self.lists, self.hints)
            name = ex['names'][0]
            self.assertIn(' ', name)
            self.assertEqual(name + ' ' + name.split(' ')[0], ex['text'])

    def test_surname_and_hint_before_name_refer_to_that_name(self):
        rnd = random.Random(5)
        nm = g.Names(rnd, set(), lambda n: True)
        hints = {'김': ['쇠 금']}
        for _ in range(300):
            ex = g.render('{SUR}씨 {HINT} 자 {SP}', rnd, nm, self.lists, hints)
            sur = ex['names'][0].split(' ')[0]
            want_hint = '쇠 금' if sur == '김' else sur
            self.assertEqual(f'{sur}씨 {want_hint} 자 {ex["names"][0]}', ex['text'])

    def test_same_template_repeats_same_person(self):
        rnd = random.Random(6)
        nm = g.Names(rnd, set(), lambda n: True)
        for _ in range(200):
            ex = g.render('{N} 다시 {N} {SP} 그리고 {N2}', rnd, nm, self.lists, self.hints)
            a, b, c, d = ex['names']
            self.assertEqual(a, b)
            self.assertEqual(a, c.replace(' ', ''))
            self.assertNotEqual(a, d)

    def test_eval_shape_dropped_even_with_filler(self):
        sections = dict(self.sections, agent_cue=['{N} 고객님 맞나요'], self_intro=['<네 |>{N} 고객님 맞나요'])
        shapes = {g.core_shape('아 네 김하나 고객님 맞나요?', [(4, 7)]): ('x.txt', 1)}
        self.assertEqual({'X고객님맞나요'}, set(shapes))
        rnd = random.Random(7)
        nm = g.Names(rnd, set(), lambda n: True)
        rows = g.generate(500, rnd, nm, sections, self.lists, self.hints, 0.3, set(), shapes)
        named = [r for r in rows if r['spans']]
        self.assertTrue(rows)
        self.assertFalse(any('고객님' in r['text'] for r in named))

    def test_list_words_never_become_names(self):
        rnd = random.Random(8)
        nm = g.Names(rnd, set(), lambda n: True, nonnames={s + g_ for s in nm_surnames() for g_ in ['가']})
        for _ in range(2000):
            s, gv = nm.full()
            self.assertFalse(len(gv) == 1 and gv == '가')

    def test_slot_negative_skips_name_asserting_templates(self):
        sections = dict(self.sections, agent_cue=['성함이 {N} 님이시죠'], weak=['{N} 쪽으로요'])
        rnd = random.Random(9)
        nm = g.Names(rnd, set(), lambda n: True)
        rows = g.generate(400, rnd, nm, sections, self.lists, self.hints, 0.5, set())
        slot = [r for r in rows if r['kind'].startswith('slot_negative')]
        self.assertTrue(slot)
        self.assertFalse(any('성함' in r['text'] for r in slot))

    def test_generate_gives_up_instead_of_looping(self):
        sections = dict(self.sections, negative=['고정 문장'])
        rnd = random.Random(10)
        nm = g.Names(rnd, set(), lambda n: True)
        with self.assertRaises(SystemExit):
            g.generate(5000, rnd, nm, sections, self.lists, self.hints, 1.0, set())

    def test_slot_negative_has_no_labels(self):
        rnd = random.Random(3)
        nm = g.Names(rnd, set(), lambda n: True)
        ex = g.render('{N} 고객님', rnd, nm, self.lists, self.hints, as_negative=True)
        self.assertEqual([], ex['spans'])
        self.assertIn(ex['text'].split()[0], self.lists['WORD'] + self.lists['PLACE'] + self.lists['PRODUCT'])

    def test_tidy_and_noisy_keep_positions(self):
        rnd = random.Random(4)
        nm = g.Names(rnd, set(), lambda n: True)
        for _ in range(500):
            ex = g.render('  <네 |>{N}{과|와}  {N2} <|요>', rnd, nm, self.lists, self.hints)
            ex['kind'] = 'multi'
            g.check(ex)
            out = g.noisy(rnd, ex)
            g.check(out)
            self.assertEqual(ex['names'], out['names'])

    def test_bad_templates_rejected(self):
        for bad in ['{X} 님', '안녕 {이|가}', '{N} [[x]]', '{N} <a|b']:
            with self.assertRaises(ValueError, msg=bad):
                g.validate_template('t', bad)

    def test_banned_names_never_appear_even_unlabeled(self):
        banned = {'가나다'}
        self.assertTrue(g.contains_banned('저 가나 다예요', banned))
        self.assertFalse(g.contains_banned('저 가나예요', banned))

    def test_deterministic(self):
        a = make(self.sections, self.lists, self.hints, 300)
        b = make(self.sections, self.lists, self.hints, 300)
        self.assertEqual(a, b)

    def test_train_dev_names_disjoint(self):
        tr = make(self.sections, self.lists, self.hints, 3000)
        dv = make(self.sections, self.lists, self.hints, 800, dev=True, seed=12)

        def names(rows, given):
            return {n for r in rows for n, k in [(x.replace(' ', ''), r['kind']) for x in r['names']]
                    if k.startswith('given') == given}
        self.assertEqual(set(), names(tr, False) & names(dv, False))
        self.assertEqual(set(), names(tr, True) & names(dv, True))

    def test_shape(self):
        self.assertEqual('네X이에요', g._shape('네 김하나이에요.', [(2, 5)]))


class RealTemplatesTest(unittest.TestCase):
    """실제 templates.txt 로 만든 데이터: 평가셋 이름·문장 모양 겹침이 없어야 한다"""

    @classmethod
    def setUpClass(cls):
        cls.sections, cls.lists, cls.hints = g.load_templates()
        cls.banned = g.eval_names()
        cls.rows = make(cls.sections, cls.lists, cls.hints, 8000)

    def test_no_eval_names_anywhere(self):
        self.assertGreater(len(self.banned), 500)
        long = {b for b in self.banned if len(b) >= 3}
        self.assertFalse(any(g.contains_banned(r['text'], long) for r in self.rows))
        self.assertFalse({n.replace(' ', '') for r in self.rows for n in r['names']} & self.banned)

    def test_no_eval_sentence_shapes(self):
        long_hits, _ = g.shape_overlap(self.rows, g.eval_shapes())
        self.assertEqual({}, long_hits)

    def test_mix(self):
        kinds = {r['kind'].split('+')[0] for r in self.rows}
        self.assertTrue({'negative', 'slot_negative', 'agent_cue', 'weak', 'given', 'spelled'} <= kinds)
        neg = [r for r in self.rows if 'negative' in r['kind']]
        self.assertTrue(0.2 < len(neg) / len(self.rows) < 0.4)
        self.assertTrue(all(not r['spans'] for r in neg))
        # 이름이 문장 맨 앞에만 오지 않는다
        starts = [s for r in self.rows for s, _ in r['spans']]
        self.assertLess(sum(1 for s in starts if s == 0) / len(starts), 0.35)

    def test_rare_surnames_present(self):
        firsts = [n[0] for r in self.rows for n in r['names'] if not r['kind'].startswith('given')]
        rare = sum(1 for c in firsts if c in '탁편옥반염길국명육감용왕')
        self.assertGreater(rare / len(firsts), 0.02)


if __name__ == '__main__':
    unittest.main()
