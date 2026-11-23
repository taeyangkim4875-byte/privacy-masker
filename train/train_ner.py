"""
3단계 이름 인식 모델 학습 → ONNX 내보내기 → INT8 양자화 → 평가. 학습 환경(train/.venv) 전용, 배포물에 포함하지 않는다.

    train/.venv/Scripts/python train/train_ner.py                    # 학습 + 내보내기 + 평가
    train/.venv/Scripts/python train/train_ner.py --eval-only        # 저장된 ONNX 로 평가만

산출물(train/out/model/, 커밋 안 함): model.onnx(INT8), vocab.txt, model.json(라벨·최대 길이·임계값·학습 인자·SHA-256),
tokenizer-golden.jsonl(Java 토크나이저 골든 테스트용, 가짜 문장), eval-report-dev.txt / eval-report-holdout.txt
보류셋은 --holdout 을 줄 때만 잰다. 학습 설정은 합성 dev 와 개발용 평가셋만 보고 정한다
사전학습 모델: monologg/koelectra-small-v3-discriminator (Apache-2.0). 학습 환경에서만 받는다
"""
import argparse
import hashlib
import json
import random
import time
from pathlib import Path

import numpy as np
import torch

import ner_common as nc

BASE = 'monologg/koelectra-small-v3-discriminator'
OUT = nc.ROOT / 'train/out'
MODEL_DIR = OUT / 'model'


def encode(tok, rows, max_len):
    enc = tok([r['text'] for r in rows], truncation=True, max_length=max_len, return_offsets_mapping=True,
              padding=False)
    feats = []
    for i, r in enumerate(rows):
        offs = enc['offset_mapping'][i]
        feats.append({
            'input_ids': enc['input_ids'][i],
            'labels': nc.bio_labels(offs, r['spans']),
        })
    return feats


def batches(feats, bs, shuffle, rnd):
    idx = list(range(len(feats)))
    if shuffle:
        rnd.shuffle(idx)
    for k in range(0, len(idx), bs):
        chunk = [feats[i] for i in idx[k:k + bs]]
        n = max(len(f['input_ids']) for f in chunk)
        ids = torch.zeros((len(chunk), n), dtype=torch.long)
        att = torch.zeros((len(chunk), n), dtype=torch.long)
        lab = torch.full((len(chunk), n), -100, dtype=torch.long)
        for j, f in enumerate(chunk):
            L = len(f['input_ids'])
            ids[j, :L] = torch.tensor(f['input_ids'])
            att[j, :L] = 1
            lab[j, :L] = torch.tensor(f['labels'])
        yield ids, att, lab


def train(a):
    from transformers import AutoModelForTokenClassification, AutoTokenizer, get_linear_schedule_with_warmup
    torch.manual_seed(a.seed)
    torch.set_num_threads(a.threads)
    tok = AutoTokenizer.from_pretrained(BASE)
    model = AutoModelForTokenClassification.from_pretrained(
        BASE, num_labels=len(nc.LABELS), id2label=dict(enumerate(nc.LABELS)), label2id={l: i for i, l in enumerate(nc.LABELS)})
    tr = [json.loads(l) for l in open(OUT / 'synth-train.jsonl', encoding='utf-8')][:a.limit or None]
    dv = [json.loads(l) for l in open(OUT / 'synth-dev.jsonl', encoding='utf-8')]
    ftr = encode(tok, tr, a.max_len)
    opt = torch.optim.AdamW(model.parameters(), lr=a.lr, weight_decay=0.01)
    steps = a.epochs * ((len(ftr) + a.batch - 1) // a.batch)
    sch = get_linear_schedule_with_warmup(opt, int(steps * 0.06), steps)
    # 중간 저장: 학습이 끊겨도(메모리 부족 등) --resume 으로 이어 간다. 에폭마다 섞는 순서는 (seed, 에폭)으로 정해져 있어
    # 이어 갈 때 같은 순서에서 이미 한 배치만 건너뛴다. 학습 데이터·인자가 바뀌면 이어 가지 않는다
    ckpt = OUT / 'checkpoint.pt'
    sig = f'{a.epochs}|{a.batch}|{a.lr}|{a.seed}|{a.max_len}|{len(ftr)}|{sha256(OUT / "synth-train.jsonl")}'
    step = 0
    if a.resume and ckpt.exists():
        st = torch.load(ckpt, weights_only=False)
        if st['sig'] != sig:
            raise SystemExit('checkpoint.pt 가 지금 학습 데이터·인자와 다릅니다. 지우고 처음부터 학습하세요')
        model.load_state_dict(st['model'])
        opt.load_state_dict(st['opt'])
        sch.load_state_dict(st['sch'])
        torch.set_rng_state(st['rng'])
        step = st['step']
        print(f'중간 저장에서 이어 감: {step}/{steps} 단계', flush=True)
    per_epoch = (len(ftr) + a.batch - 1) // a.batch
    model.train()
    t0 = time.time()
    for ep in range(a.epochs):
        if step >= (ep + 1) * per_epoch:
            continue
        done_in_epoch = step - ep * per_epoch
        for k, (ids, att, lab) in enumerate(batches(ftr, a.batch, True, random.Random(a.seed * 100 + ep))):
            if k < done_in_epoch:
                continue
            loss = model(input_ids=ids, attention_mask=att, labels=lab).loss
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            opt.step()
            sch.step()
            opt.zero_grad()
            step += 1
            if step % 100 == 0:
                print(f'epoch {ep + 1} step {step}/{steps} loss {loss.item():.4f} {time.time() - t0:.0f}s', flush=True)
            if step % a.save_every == 0 or step == steps:
                tmp = ckpt.with_suffix('.tmp')
                torch.save({'sig': sig, 'step': step, 'model': model.state_dict(), 'opt': opt.state_dict(),
                            'sch': sch.state_dict(), 'rng': torch.get_rng_state()}, tmp)
                tmp.replace(ckpt)
        model.eval()
        pt = torch_predictor(tok, model, a.max_len, a.threshold)
        dev_score = nc.Score()
        for i, r in enumerate(dv):
            dev_score.add(i, [tuple(s) for s in r['spans']], pt(r['text']))
        print(f'epoch {ep + 1} dev(합성, 이름 겹침 없음): {dev_score}', flush=True)
        model.train()
    model.eval()
    return tok, model, time.time() - t0


def torch_predictor(tok, model, max_len, threshold):
    def predict(text):
        enc = tok(text, truncation=True, max_length=max_len, return_offsets_mapping=True, return_tensors='pt')
        offs = enc.pop('offset_mapping')[0].tolist()
        with torch.no_grad():
            logits = model(input_ids=enc['input_ids'], attention_mask=enc['attention_mask']).logits[0]
        probs = torch.softmax(logits, -1).tolist()
        return nc.strip_spans(text, nc.decode(offs, probs, threshold))
    return predict


def export(tok, model, a):
    """ONNX(fp32) → 동적 INT8 양자화. 입력 input_ids, attention_mask, token_type_ids / 출력 logits"""
    from onnxruntime.quantization import QuantType, quantize_dynamic
    MODEL_DIR.mkdir(parents=True, exist_ok=True)
    fp32 = OUT / 'model-fp32.onnx'
    dummy = tok('네 김하나 고객님', return_tensors='pt')
    torch.onnx.export(
        model, (dummy['input_ids'], dummy['attention_mask'], dummy['token_type_ids']), str(fp32),
        input_names=['input_ids', 'attention_mask', 'token_type_ids'], output_names=['logits'],
        dynamic_axes={k: {0: 'batch', 1: 'seq'} for k in ['input_ids', 'attention_mask', 'token_type_ids', 'logits']},
        opset_version=17, dynamo=False)
    q = MODEL_DIR / 'model.onnx'
    # 양자화기의 shape inference(C++)는 한글이 든 Windows 경로의 임시 파일을 찾지 못한다(사용자 폴더 이름이 한글).
    # 임시 폴더를 ASCII 경로로 잠시 바꾼다(PIIMASK_ASCII_TMP, 기본 C:/Users/Public/piimask-tmp). 끝나면 지운다
    import os
    import shutil
    import tempfile
    import onnx
    old_tmp = tempfile.tempdir
    ascii_tmp = None
    if not str(tempfile.gettempdir()).isascii():
        base = Path(os.environ.get('PIIMASK_ASCII_TMP', 'C:/Users/Public'))
        base.mkdir(parents=True, exist_ok=True)
        # 그 아래 새 폴더를 만들어 쓰고 그 폴더만 지운다(기존 폴더를 지우지 않게)
        ascii_tmp = Path(tempfile.mkdtemp(prefix='piimask-quant-', dir=str(base)))
        tempfile.tempdir = str(ascii_tmp)
    try:
        quantize_dynamic(onnx.load(str(fp32)), str(q), weight_type=QuantType.QInt8)
    finally:
        tempfile.tempdir = old_tmp
        if ascii_tmp is not None:
            shutil.rmtree(ascii_tmp, ignore_errors=True)
    tok.save_pretrained(str(MODEL_DIR))
    return q


def onnx_predictor(tok, path, max_len, threshold):
    import onnxruntime as ort
    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    sess = ort.InferenceSession(str(path), so, providers=['CPUExecutionProvider'])

    def predict(text):
        enc = tok(text, truncation=True, max_length=max_len, return_offsets_mapping=True, return_tensors='np')
        offs = enc['offset_mapping'][0].tolist()
        logits = sess.run(['logits'], {k: enc[k].astype(np.int64) for k in ['input_ids', 'attention_mask', 'token_type_ids']})[0][0]
        e = np.exp(logits - logits.max(-1, keepdims=True))
        probs = (e / e.sum(-1, keepdims=True)).tolist()
        return nc.strip_spans(text, nc.decode(offs, probs, threshold))
    return predict, sess


def evaluate(predict, threshold, sets):
    lines = [f'임계값 {threshold}']
    summary = {}
    for name, dialog, title in sets:
        samples = nc.load_eval(name, dialog)
        by = nc.score_set(samples, predict)
        lines.append(f'{title} {name} {len(samples)}문장')
        for k, v in by.items():
            lines.append(f'  {k}: {v}')
        lines.append(f'  누락 줄({len(by["전체"].miss)}): {by["전체"].miss[:40]}')
        lines.append(f'  오탐 줄({len(by["전체"].fp)}): {by["전체"].fp[:40]}')
        summary[name] = {'recall': round(by['전체'].recall(), 4), 'precision': round(by['전체'].precision(), 4),
                         'predicted': by['전체'].pred}
    return '\n'.join(lines), summary


def golden(tok, path):
    """Java WordPiece 토크나이저 골든: 합성 dev 일부 + 경계 사례. 전부 가짜 문장"""
    dv = [json.loads(l)['text'] for l in open(OUT / 'synth-dev.jsonl', encoding='utf-8')][:300]
    edge = ['', '   ', 'ABC def', '010-1234-5678 로 연락 주세요', 'user01@example.com', '네!!! 맞아요???',
            '가나다라마바사아자차카타파하' * 4, '고객님ㅋㅋ ㅎㅎ', '①번 항목', '카드 4111-1111-1111-1111', 'Café 라떼',
            '\t탭\n줄바꿈', '漢字 섞인 문장', '😀 이모지', '네 김 하 나 고객님',
            # 한자 범위 경계(HF 는 U+2B820~2B91F 를 한자로 보지 않음), 비BMP 문자, 여러 공백·기호
            '가' + chr(0x2B81F) + '나', '가' + chr(0x2B820) + '나', '가' + chr(0x2B920) + '나', '가' + chr(0x2CEB0) + '나',
            ' 공백 ', '~`^ 기호 ¡¿ «»']
    with open(path, 'w', encoding='utf-8', newline='\n') as f:
        for t in dv + edge:
            enc = tok(t, return_offsets_mapping=True, truncation=False)
            f.write(json.dumps({'text': t, 'ids': enc['input_ids'], 'offsets': enc['offset_mapping']}, ensure_ascii=False) + '\n')


def write_props(meta):
    """Java(masking-model NameModel)가 읽는 설정. 값은 ASCII 만"""
    props = {'name': meta['name'], 'version': meta['version'], 'sha256': meta['sha256'], 'labels': ','.join(meta['labels']),
             'maxLength': meta['maxLength'], 'threshold': meta['threshold'], 'base': meta['base'],
             'vocabSha256': sha256(MODEL_DIR / 'vocab.txt')}
    (MODEL_DIR / 'model.properties').write_text(
        '# generated by train/train_ner.py\n' + ''.join(f'{k}={v}\n' for k, v in props.items()), encoding='ascii')


def sha256(p):
    h = hashlib.sha256()
    with open(p, 'rb') as f:
        for b in iter(lambda: f.read(1 << 20), b''):
            h.update(b)
    return h.hexdigest()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--epochs', type=int, default=2)
    ap.add_argument('--batch', type=int, default=32)
    ap.add_argument('--lr', type=float, default=5e-5)
    ap.add_argument('--max-len', type=int, default=128)
    ap.add_argument('--threshold', type=float, default=None, help='학습 시 모델 기본값(기본 0.5). --eval-only 에서는 평가 임계값(기본은 모델 값)')
    ap.add_argument('--threads', type=int, default=12)
    ap.add_argument('--seed', type=int, default=7)
    ap.add_argument('--limit', type=int, default=0, help='학습 문장 수 제한(동작 확인용)')
    ap.add_argument('--resume', action='store_true', help='train/out/checkpoint.pt 에서 이어 학습')
    ap.add_argument('--save-every', type=int, default=200, help='중간 저장 간격(단계)')
    ap.add_argument('--eval-only', action='store_true')
    ap.add_argument('--holdout', action='store_true', help='보류셋도 잰다(학습 설정을 정한 뒤 한 번만)')
    a = ap.parse_args()

    from transformers import AutoTokenizer
    if a.eval_only:
        # 내보낼 때 저장한 토크나이저(없으면 학습과 같은 기본 모델의 것, HF 캐시)
        tok = AutoTokenizer.from_pretrained(str(MODEL_DIR) if (MODEL_DIR / 'tokenizer_config.json').exists() else BASE)
        meta = json.loads((MODEL_DIR / 'model.json').read_text(encoding='utf-8'))
        a.max_len = meta['maxLength']
        if a.threshold is None:
            a.threshold = meta['threshold']
    else:
        if a.threshold is None:
            a.threshold = 0.5
        tok, model, secs = train(a)
        q = export(tok, model, a)
        # ONNX(INT8) 와 torch 예측이 얼마나 같은지(양자화 손실 확인)
        pt = torch_predictor(tok, model, a.max_len, a.threshold)
        ox, _ = onnx_predictor(tok, q, a.max_len, a.threshold)
        dv = [json.loads(l)['text'] for l in open(OUT / 'synth-dev.jsonl', encoding='utf-8')]
        same = sum(pt(t) == ox(t) for t in dv)
        print(f'INT8 ONNX 와 torch 예측 일치: {same}/{len(dv)}')
        meta = {
            'name': 'pii-name-ner', 'base': BASE, 'labels': nc.LABELS, 'maxLength': a.max_len,
            'threshold': a.threshold, 'lowercase': False, 'quantization': 'dynamic-int8',
            'train': {'epochs': a.epochs, 'batch': a.batch, 'lr': a.lr, 'seed': a.seed, 'seconds': round(secs),
                      'data': 'gen_synth.py 기본 인자', 'onnxTorchAgreement': f'{same}/{len(dv)}'},
            'createdAt': time.strftime('%Y-%m-%dT%H:%M:%S'),
        }
        meta['version'] = time.strftime('%Y%m%d') + '-' + sha256(q)[:8]
        meta['sha256'] = sha256(q)
        (MODEL_DIR / 'model.json').write_text(json.dumps(meta, ensure_ascii=False, indent=2), encoding='utf-8')

    write_props(meta)
    golden(tok, MODEL_DIR / 'tokenizer-golden.jsonl')
    predict, _ = onnx_predictor(tok, MODEL_DIR / 'model.onnx', a.max_len, a.threshold)
    # Java NameModel 대조용: 합성 dev 문장(가짜)의 ONNX 예측 스팬(모델 임계값 기준)
    gold_pred, _ = onnx_predictor(tok, MODEL_DIR / 'model.onnx', a.max_len, meta['threshold'])
    with open(MODEL_DIR / 'model-golden.jsonl', 'w', encoding='utf-8', newline='\n') as f:
        for t in [json.loads(l)['text'] for l in open(OUT / 'synth-dev.jsonl', encoding='utf-8')][:500]:
            f.write(json.dumps({'text': t, 'spans': [list(s) for s in gold_pred(t)]}, ensure_ascii=False) + '\n')
    sets = nc.DEV_SETS + (nc.HOLDOUT_SETS if a.holdout else [])
    report, summary = evaluate(predict, a.threshold, sets)
    print(report)
    if a.holdout:
        # 보류셋 측정은 덮어쓰지 않고 시각과 함께 이어 쓴다(몇 번 쟀는지 남게)
        with open(MODEL_DIR / 'eval-report-holdout.txt', 'a', encoding='utf-8') as f:
            f.write(f"=== {time.strftime('%Y-%m-%dT%H:%M:%S')} 모델 {meta['version']}\n" + report + '\n')
    else:
        (MODEL_DIR / 'eval-report-dev.txt').write_text(f"모델 {meta['version']}\n" + report + '\n', encoding='utf-8')
    t0 = time.time()
    texts = [s[2] for s in nc.load_eval('names-handwritten.txt', False)] * 3
    for t in texts:
        predict(t)
    print(f'처리량(Python ONNX, 문장 하나씩, 4스레드): {len(texts) / (time.time() - t0):.0f} 문장/초')


if __name__ == '__main__':
    main()
