"""
개발용 평가셋에서 임계값별 Recall·Precision 과 오탐 예시를 본다(보류셋은 보지 않는다).

    train/.venv/Scripts/python train/sweep.py
    train/.venv/Scripts/python train/sweep.py --show-fp names-probe-negative.txt --threshold 0.5
"""
import argparse

from transformers import AutoTokenizer

import ner_common as nc
from train_ner import BASE, MODEL_DIR, onnx_predictor


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--thresholds', default='0.5,0.7,0.8,0.9,0.95,0.98')
    ap.add_argument('--show-fp', default='')
    ap.add_argument('--threshold', type=float, default=0.5)
    a = ap.parse_args()
    tok = AutoTokenizer.from_pretrained(BASE)
    sets = [(n, d, t) for n, d, t in nc.DEV_SETS]
    if a.show_fp:
        name, dialog, _ = next(s for s in sets if s[0] == a.show_fp)
        predict, _ = onnx_predictor(tok, MODEL_DIR / 'model.onnx', 128, a.threshold)
        for line, section, text, gold in nc.load_eval(name, dialog):
            fp = [p for p in predict(text) if not any(p[0] < g[1] and g[0] < p[1] for g in gold)]
            if fp:
                print(line, section, '|', text, '|', [text[s:e] for s, e in fp])
        return
    for th in [float(x) for x in a.thresholds.split(',')]:
        predict, _ = onnx_predictor(tok, MODEL_DIR / 'model.onnx', 128, th)
        row = []
        for name, dialog, title in sets:
            sc = nc.score_set(nc.load_eval(name, dialog), predict)['전체']
            row.append(f'{name.replace("names-", "")[:14]} R {sc.recall():.3f} P {sc.precision():.3f} 오탐 {sc.pred - sc.correct}')
        print(f'{th:.2f} | ' + ' | '.join(row))


if __name__ == '__main__':
    main()
