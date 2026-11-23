"""
3단계 합성 학습 데이터 생성기: 상담 발화 템플릿(train/templates.txt) x 가짜 이름. 실제 개인정보는 없다.

    python train/gen_synth.py                       # train/out/synth-train.jsonl, synth-dev.jsonl
    python train/gen_synth.py --train 40000 --dev 2000 --seed 7
    python train/gen_synth.py --check-only          # 생성해 보고 평가셋 겹침만 검사(파일 안 씀)

한 줄에 {"text": 발화, "spans": [[시작, 끝], ...], "kind": 템플릿 종류}. 위치는 파이썬 문자열(코드포인트) 기준.
한국어 음절은 모두 BMP 라 Java UTF-16 위치와 같다.

평가 오염 방지
- 템플릿 문구(templates.txt)는 평가셋을 보지 않은 작성자가 따로 썼다. 이 파일에는 문구를 두지 않는다
- 평가셋(masking-core/src/test/resources/eval/*.txt)은 이름을 빼고 겹침을 검사하는 데만 읽는다
  - 평가셋 이름(3자 이상)이 생성 문장 어디에든(라벨 밖 부분 문자열 포함) 나오면 그 문장을 버린다
  - 이름을 X 로 바꾼 문장 모양이 평가셋 문장 모양과 같으면(이름 밖 글자 6자 이상) 그 문장을 버린다.
    블라인드 템플릿도 "X 고객님 맞으세요" 같은 흔한 상용구는 우연히 같을 수 있어서, 거부 대신 버리고 건수를 출력한다
- 이름 음절·성씨는 기본 사전 리소스(given-syllables.txt, surnames.txt, 평가셋보다 먼저 있던 파일)에서 가져온다
- 평가셋에 이름만(2음절) 나온 것은 모든 이름의 이름 부분에서도 뺀다(평가셋 성+이름의 이름 부분은 빼지 않음)
- 일반어 목록(list:WORD·PLACE·PRODUCT)과 기본 예외 사전의 말은 이름으로 만들지 않는다(같은 글자에 반대 라벨이 붙지 않게)
- dev 셋은 train 과 겹치지 않는 이름으로 만든다(이름 외우기가 아닌 일반화 확인용)
- 시드 고정: 같은 인자면 같은 파일
"""
import argparse
import json
import random
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
EVAL_DIR = ROOT / 'masking-core/src/test/resources/eval'
DICT_DIR = ROOT / 'masking-core/src/main/resources/com/piimask/core/dict'
TEMPLATES = Path(__file__).resolve().parent / 'templates.txt'

# 흔한 성씨 비중(대략). 사전의 나머지 성씨는 1. 뽑을 때 30%는 사전 성씨에서 고르게 뽑아 희귀 성씨도 충분히 나오게 한다
COMMON_WEIGHTS = {
    '김': 210, '이': 145, '박': 85, '최': 47, '정': 43, '강': 24, '조': 21, '윤': 21, '장': 20, '임': 17,
    '한': 15, '오': 15, '서': 15, '신': 15, '권': 14, '황': 14, '안': 14, '송': 14, '류': 9, '유': 9,
    '전': 11, '홍': 11, '고': 9, '문': 9, '양': 9, '손': 9, '배': 8, '백': 8, '허': 6, '남': 5,
}
UNIFORM_SHARE = 0.3
NAME_SLOTS = ('N', 'N2', 'G', 'SP')
LIST_SLOTS = ('REL', 'ROLE', 'PLACE', 'PRODUCT', 'BANK', 'INTENT', 'WORD')
POSITIVE_WEIGHTS = {'agent_cue': 18, 'self_intro': 18, 'weak': 16, 'bare': 10, 'given': 8, 'spelled': 6, 'multi': 6, 'dialog': 4}
# 자기소개 템플릿("저는 {N}입니다")에 일반어를 넣으면 사람 이름처럼 쓰인 문장이 돼 라벨 잡음이 되므로 뺀다.
# 남은 구역에서도 "이름이 …", "성함 …" 처럼 그 자리가 이름이라고 말하는 템플릿은 쓰지 않는다
SLOT_NEGATIVE_FROM = ('agent_cue', 'weak')
NAME_ASSERTING = ('성함', '이름', '성명', '명의', '예금주', '본인', '저는', '제가', '사람은', '사람이', '주인', '라고', '이라고')
# 발화 앞 군말. 이름이 문장 맨 앞에만 오지 않게 25% 확률로 붙인다
FILLERS = ['네 ', '아 ', '음 ', '어 ', '저기 ', '아 네 ', '네네 ', '그 ']
FILLER_WORDS = {w for f in FILLERS for w in f.split()} | {'네', '아', '음', '어', '저기', '그', '예'}
MAX_ATTEMPTS_PER_ROW = 50
FILLER_SHARE = 0.25
SLOT_NEGATIVE_SHARE = 0.3  # 하드 네거티브 중 "이름 자리에 일반어" 문장 비율
# 나머지 하드 네거티브 중 짧은 일반어 발화(negative_short: "{WORD}인데요" 처럼 자기소개와 꼴이 같은 문장) 비율.
# 1차 학습에서 개발용 평가셋의 "일반어 + 인데요" 꼴 오탐이 많아 넣었다(보류셋은 보지 않음)
SHORT_NEGATIVE_SHARE = 0.4
DIGITS = '공일이삼사오육칠팔구'
SHAPE_MIN_CONTEXT = 6


def resource_words(name):
    out = []
    for line in (DICT_DIR / name).read_text(encoding='utf-8').splitlines():
        if line.startswith('#'):
            continue
        out += line.split()
    return out


def has_final(ch):
    """한글 음절에 받침이 있는가"""
    c = ord(ch[-1])
    return 0xAC00 <= c <= 0xD7A3 and (c - 0xAC00) % 28 != 0


def josa(word, with_final, without_final):
    return with_final if has_final(word) else without_final


# ---------- 템플릿 파일 ----------

TOKEN = re.compile(r'\{([A-Z0-9]+)\}|\{([^{}|]*)\|([^{}|]*)\}|<([^<>]*)>')


def load_templates(path=TEMPLATES):
    """templates.txt → (구역별 템플릿, list:* 목록, 성씨별 힌트)"""
    sections = {}
    cur = None
    for i, raw in enumerate(path.read_text(encoding='utf-8').splitlines(), 1):
        line = raw.strip()
        if not line or (line.startswith('#') and not line.startswith('## ')):
            continue
        if line.startswith('## '):
            cur = line[3:].strip()
            sections.setdefault(cur, [])
            continue
        if cur is None:
            raise ValueError(f'templates.txt {i}: 구역 밖 줄')
        sections[cur].append(line)
    hints = {}
    for h in sections.pop('hints', []):
        k, _, v = h.partition('=')
        hints.setdefault(k.strip(), []).append(v.strip())
    lists = {k[5:]: v for k, v in sections.items() if k.startswith('list:')}
    if 'WORD2' in lists:
        lists['WORD'] = list(dict.fromkeys(lists['WORD'] + lists.pop('WORD2')))
    sections = {k: v for k, v in sections.items() if not k.startswith('list:')}
    for k, items in sections.items():
        for t in items:
            validate_template(k, t)
    for k in LIST_SLOTS:
        if not lists.get(k):
            raise ValueError(f'templates.txt: list:{k} 가 비어 있음')
    return sections, lists, hints


def validate_template(section, t):
    for m in TOKEN.finditer(t):
        slot = m.group(1)
        if slot and slot not in NAME_SLOTS + LIST_SLOTS + ('SUR', 'HINT', 'DIG'):
            raise ValueError(f'{section}: 모르는 슬롯 {{{slot}}}: {t}')
        if m.group(2) is not None and (m.start() == 0 or t[m.start() - 1] != '}'):
            raise ValueError(f'{section}: 조사 묶음이 슬롯 바로 뒤가 아님: {t}')
    if any(c in TOKEN.sub('', t) for c in '{}<>[]'):
        raise ValueError(f'{section}: 괄호 형식 오류: {t}')


# ---------- 이름 ----------

def eval_names():
    """평가셋에 [[ ]] 로 나온 이름(공백 제거)과 시드 정답 이름. 학습 이름에서 뺀다"""
    out = set()
    for f in EVAL_DIR.glob('*.txt'):
        t = f.read_text(encoding='utf-8')
        out |= {m.replace(' ', '') for m in re.findall(r'\[\[(.+?)\]\]', t)}
        if f.name == 'seed-names.txt':
            for line in t.splitlines():
                if '\t' in line and not line.startswith('#'):
                    out |= {n for n in line.split('\t', 1)[1].split('|') if n}
    return out


def split_keep(dev):
    """이름 문자열 해시로 train/dev 를 나눈다(약 10%가 dev)"""
    def keep(n):
        h = sum(ord(c) * (i + 7) for i, c in enumerate(n)) % 10
        return (h == 3) == dev
    return keep


class Names:
    """이름 생성기. banned 는 쓰지 않는 이름(평가셋 이름), keep 은 train/dev 분리 조건"""

    def __init__(self, rnd, banned, keep, nonnames=()):
        self.rnd = rnd
        self.banned = banned
        self.keep = keep
        self.nonnames = set(nonnames)
        self.surnames = resource_words('surnames.txt')
        self.weights = [COMMON_WEIGHTS.get(s, 1) for s in self.surnames]
        self.syllables = [s for s in resource_words('given-syllables.txt') if len(s) == 1]

    def surname(self):
        if self.rnd.random() < UNIFORM_SHARE:
            return self.rnd.choice(self.surnames)
        return self.rnd.choices(self.surnames, self.weights)[0]

    def given(self):
        if self.rnd.random() < 0.04:
            return self.rnd.choice(self.syllables)
        while True:
            a, b = self.rnd.choice(self.syllables), self.rnd.choice(self.syllables)
            if a != b:
                return a + b

    def full(self):
        while True:
            s, g = self.surname(), self.given()
            n = s + g
            if n not in self.banned and g not in self.banned and n not in self.nonnames and self.keep(n):
                return s, g

    def given_only(self):
        while True:
            g = self.given()
            if len(g) == 2 and g not in self.banned and g not in self.nonnames and self.keep(g):
                return g


def spaced(s, g):
    return (' '.join(s) if len(s) == 1 else s) + ' ' + ' '.join(g)


def digits(rnd):
    return ' '.join(''.join(rnd.choice(DIGITS) for _ in range(rnd.choice([2, 3, 4]))) for _ in range(rnd.choice([1, 2, 3])))


# ---------- 채우기 ----------

def render(t, rnd, nm, lists, hints, as_negative=False):
    """
    템플릿을 채워 {'text', 'spans', 'names'} 를 만든다. as_negative 면 이름 자리에 일반어를 넣고 라벨을 달지 않는다.
    names 는 각 스팬에 넣은 이름(검사용, 파일에는 쓰지 않음)
    """
    out = []
    spans = []
    names = []
    # 한 템플릿 안의 {N} 과 {SP} 는 같은 사람(반복·띄어 부르기), {N2} 는 다른 사람. {SUR}/{HINT} 는 그 사람의 성씨
    s1, g1 = nm.full()
    while True:
        s2, g2 = nm.full()
        if s2 + g2 != s1 + g1:
            break
    neg_words = lists['WORD'] + lists['PLACE'] + lists['PRODUCT']
    neg1 = rnd.choice(neg_words)

    def emit(s, label):
        start = sum(len(x) for x in out)
        out.append(s)
        if label:
            spans.append([start, start + len(s)])
            names.append(s)

    pos = 0
    for m in TOKEN.finditer(t):
        out.append(t[pos:m.start()])
        pos = m.end()
        slot, ja, jb, alt = m.group(1), m.group(2), m.group(3), m.group(4)
        if slot in NAME_SLOTS:
            if as_negative:
                emit(neg1 if slot in ('N', 'SP') else rnd.choice(neg_words), False)
                continue
            if slot == 'G':
                emit(nm.given_only(), True)
            elif slot == 'N2':
                emit(s2 + g2, True)
            else:
                emit(spaced(s1, g1) if slot == 'SP' else s1 + g1, True)
        elif slot == 'SUR':
            emit(s1, False)
        elif slot == 'HINT':
            # 힌트가 없는 성씨는 성씨 글자만(템플릿의 "… 자요" 와 겹쳐 "자 자" 가 되지 않게)
            emit(rnd.choice(hints.get(s1) or [s1]), False)
        elif slot == 'DIG':
            emit(digits(rnd), False)
        elif slot in LIST_SLOTS:
            emit(rnd.choice(lists[slot]), False)
        elif ja is not None:
            prev = ''.join(out)
            out.append(josa(prev[-1:] or '가', ja, jb))
        else:
            out.append(rnd.choice(alt.split('|')))
    out.append(t[pos:])
    return tidy({'text': ''.join(out), 'spans': spans, 'names': names})


def tidy(ex):
    """앞뒤 공백과 겹친 공백을 지우고 위치를 옮긴다(이름 안 글자는 그대로)"""
    text = ex['text']
    keep = [i for i, ch in enumerate(text) if not (ch == ' ' and (i == 0 or text[i - 1] == ' '))]
    while keep and text[keep[-1]] == ' ':
        keep.pop()
    newpos = {i: j for j, i in enumerate(keep)}
    ex['text'] = ''.join(text[i] for i in keep)
    ex['spans'] = [[newpos[s], newpos[e - 1] + 1] for s, e in ex['spans']]
    return ex


def noisy(rnd, ex):
    """문장부호 제거, 띄어쓰기 삭제·추가. 위치를 함께 옮긴다. 이름 안의 글자는 바꾸지 않는다(띄어 부른 이름의 공백은 지울 수 있음)"""
    text, spans = ex['text'], ex['spans']
    out = []
    pos_map = []
    p_drop_space = rnd.choice([0.0, 0.2, 0.5])
    p_add_space = rnd.choice([0.0, 0.0, 0.05])
    for i, ch in enumerate(text):
        pos_map.append(len(out))
        in_name = any(s <= i < e for s, e in spans)
        if ch in '.,?!' and rnd.random() < 0.8:
            continue
        if ch == ' ' and rnd.random() < p_drop_space:
            continue
        out.append(ch)
        if not in_name and ch != ' ' and rnd.random() < p_add_space:
            out.append(' ')
    pos_map.append(len(out))
    new = ''.join(out)
    new_spans = []
    for s, e in spans:
        ns, ne = pos_map[s], pos_map[e]
        while ns < ne and new[ns] == ' ':
            ns += 1
        while ne > ns and new[ne - 1] == ' ':
            ne -= 1
        new_spans.append([ns, ne])
    stripped = new.rstrip()
    lead = len(stripped) - len(stripped.lstrip())
    new_spans = [[s - lead, e - lead] for s, e in new_spans]
    stripped = stripped.lstrip()
    return {'text': stripped, 'spans': new_spans, 'names': [stripped[s:e] for s, e in new_spans],
            'kind': ex['kind'] + '+noisy'}


def contains_banned(text, banned_long):
    """평가셋 이름(3자 이상)이 문장 어디에든 부분 문자열로 들어 있는가(공백 무시)"""
    t = text.replace(' ', '')
    for n in (3, 4, 5):
        for i in range(len(t) - n + 1):
            if t[i:i + n] in banned_long:
                return True
    return False


def generate(n, rnd, nm, sections, lists, hints, neg_ratio, banned_long, shapes=None, dropped=None):
    kinds = [k for k in POSITIVE_WEIGHTS if sections.get(k)]
    weights = [POSITIVE_WEIGHTS[k] for k in kinds]
    slot_neg = [t for k in SLOT_NEGATIVE_FROM for t in sections.get(k, [])
                if not any(w in t for w in NAME_ASSERTING) and '{N2}' not in t]
    out = []
    seen = set()
    attempts = 0
    while len(out) < n:
        attempts += 1
        if attempts > n * MAX_ATTEMPTS_PER_ROW:
            raise SystemExit(f'{n}문장을 만들지 못함({len(out)}문장에서 멈춤): 템플릿이 너무 적거나 neg-ratio 가 너무 큼')
        if rnd.random() < neg_ratio:
            if slot_neg and rnd.random() < SLOT_NEGATIVE_SHARE:
                ex = render(rnd.choice(slot_neg), rnd, nm, lists, hints, as_negative=True)
                ex['kind'] = 'slot_negative'
            elif sections.get('negative_short') and rnd.random() < SHORT_NEGATIVE_SHARE:
                ex = render(rnd.choice(sections['negative_short']), rnd, nm, lists, hints)
                ex['kind'] = 'negative_short'
            else:
                ex = render(rnd.choice(sections['negative']), rnd, nm, lists, hints)
                ex['kind'] = 'negative'
        else:
            kind = rnd.choices(kinds, weights)[0]
            ex = render(rnd.choice(sections[kind]), rnd, nm, lists, hints)
            ex['kind'] = kind
        if shapes is not None:
            # 군말·잡음을 붙이기 전에, 앞 군말을 뗀 모양으로 비교한다(군말만 다른 평가셋 문장도 같은 모양)
            sh = core_shape(ex['text'], ex['spans'])
            if sh in shapes and len(sh.replace('X', '')) >= SHAPE_MIN_CONTEXT:
                if dropped is not None:
                    dropped[sh] = dropped.get(sh, 0) + 1
                continue
        if rnd.random() < FILLER_SHARE and ex['text'].split(' ', 1)[0] not in FILLER_WORDS:
            f = rnd.choice(FILLERS)
            ex['text'] = f + ex['text']
            ex['spans'] = [[a + len(f), b + len(f)] for a, b in ex['spans']]
        if rnd.random() < 0.3:
            ex = noisy(rnd, ex)
        if not ex['text'] or ex['text'] in seen or contains_banned(ex['text'], banned_long):
            continue
        seen.add(ex['text'])
        check(ex)
        out.append(ex)
    return out


def check(ex):
    t = ex['text']
    assert len(ex['spans']) == len(ex['names']), ex
    for (s, e), name in zip(ex['spans'], ex['names']):
        assert 0 <= s < e <= len(t), ex
        assert t[s:e] == name, ex
        assert t[s] != ' ' and t[e - 1] != ' ', ex
    assert ex['spans'] == sorted(ex['spans']), ex


# ---------- 평가셋 겹침 ----------

def _shape(text, spans):
    """이름을 X 로 바꾸고 공백·문장부호를 뺀 문장 모양"""
    parts, k = [], 0
    for s, e in spans:
        parts.append(text[k:s])
        parts.append('X')
        k = e
    parts.append(text[k:])
    return re.sub(r'[\s.,?!~]', '', ''.join(parts))


def core_shape(text, spans):
    """앞 군말(네·아·음·어·저기·그…)을 뗀 문장 모양. 평가셋과 생성 문장 모두 이 모양으로 비교한다"""
    cut = 0
    while True:
        m = re.match(r'\s*(\S+)\s+', text[cut:])
        if not m or m.group(1).strip('.,?!~') not in FILLER_WORDS or any(s < cut + m.end() for s, _ in spans):
            break
        cut += m.end()
    return _shape(text[cut:], [(s - cut, e - cut) for s, e in spans])


def eval_shapes():
    """평가셋 문장 모양 → (파일, 줄). 대화 형식은 화자 접두("상담사:", "고객:")만 뗀다"""
    out = {}
    for f in sorted(EVAL_DIR.glob('*.txt')):
        if f.name == 'seed-names.txt':
            continue
        for i, raw in enumerate(f.read_text(encoding='utf-8').splitlines(), 1):
            l = raw.strip()
            if not l or l.startswith('#'):
                continue
            l = re.sub(r'^(상담사|고객):\s*', '', l)
            text, spans, k = '', [], 0
            for m in re.finditer(r'\[\[(.+?)\]\]', l):
                text += l[k:m.start()]
                spans.append((len(text), len(text) + len(m.group(1))))
                text += m.group(1)
                k = m.end()
            text += l[k:]
            out.setdefault(core_shape(text, spans), (f.name, i))
    return out


def shape_overlap(rows, shapes):
    """생성 문장 중 평가셋과 모양이 같은 것. (긴 겹침{모양: 평가셋 위치}[이름 밖 6자 이상], 짧은 겹침 수)"""
    long_hits, short = {}, 0
    for r in rows:
        sh = core_shape(r['text'], r['spans'])
        if sh in shapes:
            if len(sh.replace('X', '')) >= SHAPE_MIN_CONTEXT:
                long_hits.setdefault(sh, shapes[sh])
            else:
                short += 1
    return long_hits, short


def build(a):
    sections, lists, hints = load_templates()
    banned = eval_names()
    banned_long = {n for n in banned if len(n) >= 3}
    shapes = eval_shapes()
    nonnames = set(lists['WORD'] + lists['PLACE'] + lists['PRODUCT']) | set(resource_words('name-exceptions.txt')) \
        | set(resource_words('non-person-words.txt'))
    results = {}
    for split, n, dev in [('train', a.train, False), ('dev', a.dev, True)]:
        rnd = random.Random(a.seed * 1000 + (1 if dev else 0))
        dropped = {}
        rows = generate(n, rnd, Names(rnd, banned, split_keep(dev), nonnames), sections, lists, hints, a.neg_ratio,
                        banned_long, shapes, dropped)
        long_hits, short = shape_overlap(rows, shapes)
        assert not long_hits
        for sh, c in sorted(dropped.items()):
            f, i = shapes[sh]
            print(f'  버린 문장 모양 {sh} x{c} (평가셋 {f} {i}번째 줄과 같음)')
        kinds = {}
        for r in rows:
            kinds[r['kind']] = kinds.get(r['kind'], 0) + 1
        print(split, len(rows), '문장, 이름', sum(len(r['spans']) for r in rows), '건, 짧은 모양 겹침', short, '건, 종류', kinds)
        results[split] = rows
    print('평가셋에서 뺀 이름', len(banned), '개')
    return results


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--train', type=int, default=40000)
    ap.add_argument('--dev', type=int, default=2000)
    ap.add_argument('--neg-ratio', type=float, default=0.3)
    ap.add_argument('--seed', type=int, default=7)
    ap.add_argument('--out', default=str(ROOT / 'train/out'))
    ap.add_argument('--check-only', action='store_true')
    a = ap.parse_args()
    results = build(a)
    if a.check_only:
        return
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    for split, rows in results.items():
        with open(out / f'synth-{split}.jsonl', 'w', encoding='utf-8', newline='\n') as f:
            for r in rows:
                f.write(json.dumps({'text': r['text'], 'spans': r['spans'], 'kind': r['kind']}, ensure_ascii=False) + '\n')


if __name__ == '__main__':
    main()
