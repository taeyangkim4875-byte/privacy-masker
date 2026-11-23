"""학습·평가 공통: 평가셋 읽기, BIO 라벨, 스팬 복원, 겹치면 맞음 채점(Java NameEvalTest 와 같은 기준)"""
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
EVAL_DIR = ROOT / 'masking-core/src/test/resources/eval'
LABELS = ['O', 'B-PER', 'I-PER']

# 개발용 평가셋: 학습 설정(에폭·임계값 등)을 고를 때 본다. (파일, 대화 형식 여부, 성격)
DEV_SETS = [
    ('names-handwritten.txt', False, '손으로 쓴 셋(개발용)'),
    ('names-dialog.txt', True, '대화 개발셋 1(고객 발화)'),
    ('names-dialog-dev2.txt', True, '대화 개발셋 2(고객 발화)'),
    ('names-probe-negative.txt', False, '이름 없는 발화(개발용)'),
]
# 보류셋: 모델은 한 번도 보지 않은 셋. --holdout 을 줄 때만 재고, 결과를 보고 학습 설정을 바꾸지 않는다
HOLDOUT_SETS = [
    ('names-holdout-model.txt', False, '모델 보류셋(대표값)'),
    ('names-holdout2.txt', False, '규칙 보류셋 2'),
    ('names-holdout.txt', False, '규칙 보류셋 1'),
    ('names-holdout-dialog.txt', True, '대화 보류셋(고객 발화)'),
]


def marked_file(path):
    """[[이름]] 표시 파일 → (줄 번호, 구역, 문장, [(시작, 끝)]). NameEvalTest.markedFile 과 같은 규칙"""
    out = []
    section = ''
    for i, raw in enumerate(Path(path).read_text(encoding='utf-8').splitlines(), 1):
        line = raw.strip()
        if line.startswith('## '):
            section = line[3:].strip()
            continue
        if not line or line.startswith('#'):
            continue
        text, gold, k = '', [], 0
        while True:
            o = line.find('[[', k)
            if o < 0:
                text += line[k:]
                break
            c = line.find(']]', o)
            if c < 0:
                raise ValueError(f'{path} {i}번째 줄: [[ 에 맞는 ]] 가 없음')
            text += line[k:o]
            s = len(text)
            text += line[o + 2:c]
            gold.append((s, len(text)))
            k = c + 2
        out.append((i, section, text, gold))
    return out


def dialog_file(path):
    """대화 형식: 고객 발화만, "고객: " 접두를 떼고 위치를 옮긴다(모델은 문맥을 쓰지 않음)"""
    out = []
    for i, section, text, gold in marked_file(path):
        if not text.startswith('고객:'):
            continue
        cut = text.index(':') + 1
        while cut < len(text) and text[cut] == ' ':
            cut += 1
        out.append((i, section, text[cut:], [(s - cut, e - cut) for s, e in gold]))
    return out


def load_eval(name, dialog):
    p = EVAL_DIR / name
    return dialog_file(p) if dialog else marked_file(p)


def bio_labels(offsets, spans):
    """토큰 오프셋([(시작, 끝)], 특수 토큰은 (0, 0)) + 이름 스팬 → 라벨 id. 특수 토큰은 -100"""
    labels = []
    for s, e in offsets:
        if s == e:
            labels.append(-100)
            continue
        lab = 0
        for a, b in spans:
            if s < b and a < e:
                lab = 1 if s <= a else 2
                break
        labels.append(lab)
    # 스팬이 토큰 중간에서 시작하면 첫 토큰이 I 가 되므로 B 로 고친다
    prev = 0
    for i, lab in enumerate(labels):
        if lab == 2 and prev not in (1, 2):
            labels[i] = 1
        if lab != -100:
            prev = labels[i]
    return labels


def decode(offsets, probs, threshold):
    """
    토큰별 확률([P(O), P(B), P(I)]) → 문자 스팬. 이름일 확률(B+I)이 threshold 이상인 토큰을 잇는다.
    B 확률이 I 보다 높은 토큰은 새 스팬을 시작한다. Java ModelDetector 와 같은 규칙으로 맞춘다
    """
    spans = []
    cur = None
    for (s, e), p in zip(offsets, probs):
        if s == e:
            continue
        is_name = p[1] + p[2] >= threshold
        if is_name and cur is not None and p[1] <= p[2]:
            cur[1] = e
        elif is_name:
            if cur is not None:
                spans.append(tuple(cur))
            cur = [s, e]
        else:
            if cur is not None:
                spans.append(tuple(cur))
            cur = None
    if cur is not None:
        spans.append(tuple(cur))
    return spans


class Score:
    def __init__(self):
        self.tp = self.gold = self.correct = self.pred = 0
        self.miss, self.fp = [], []

    def add(self, line, gold, pred):
        self.gold += len(gold)
        self.pred += len(pred)
        hit = [g for g in gold if any(p[0] < g[1] and g[0] < p[1] for p in pred)]
        ok = [p for p in pred if any(p[0] < g[1] and g[0] < p[1] for g in gold)]
        self.tp += len(hit)
        self.correct += len(ok)
        if len(hit) < len(gold):
            self.miss.append(line)
        if len(ok) < len(pred):
            self.fp.append(line)

    def recall(self):
        return 1.0 if self.gold == 0 else self.tp / self.gold

    def precision(self):
        return 1.0 if self.pred == 0 else self.correct / self.pred

    def __str__(self):
        return f'R {self.recall():.3f} ({self.tp}/{self.gold}) P {self.precision():.3f} ({self.correct}/{self.pred})'


def score_set(samples, predict):
    """predict(text) → [(시작, 끝)]. 구역별 + 전체 Score"""
    by = {}
    total = Score()
    for line, section, text, gold in samples:
        pred = predict(text)
        by.setdefault(section, Score()).add(line, gold, pred)
        total.add(line, gold, pred)
    by['전체'] = total
    return by


def strip_spans(text, spans):
    """스팬 앞뒤 공백을 뺀다"""
    out = []
    for s, e in spans:
        while s < e and text[s].isspace():
            s += 1
        while e > s and text[e - 1].isspace():
            e -= 1
        if e > s:
            out.append((s, e))
    return out


_HANGUL = re.compile('[가-힣]')
