# train/ — 3단계 이름 인식 모델 학습(배포물에 포함하지 않음)

PLAN 의 별도 저장소 `pii-ner-train` 자리. 나중에 분리할 수 있게 이 폴더 밖을 참조하지 않는다(평가셋·사전 리소스 읽기만).

- `gen_synth.py`: 합성 학습 데이터 생성기(표준 라이브러리만). 실제 개인정보 없음, 시드 고정
  - `python train/gen_synth.py` → `train/out/synth-train.jsonl`(4만), `synth-dev.jsonl`(2천)
  - 평가셋(`masking-core/src/test/resources/eval/*.txt`)의 이름은 이름 목록에서 뺀다
  - 템플릿 문구는 `templates.txt`(평가셋을 보지 않은 작성자가 씀). 템플릿을 고칠 사람도 평가셋을 보지 않는다
  - 평가셋 이름이 든 문장, 이름을 X 로 바꾼 모양이 평가셋 문장과 같은 문장은 버린다(`--check-only` 로 건수만 확인)
  - dev 는 train 과 이름이 겹치지 않는다(일반화 확인용). 평가 대표값은 dev 가 아니라 모델 보류셋
- `test_gen_synth.py`: `python -m unittest discover -s train`

`train/.venv/`(학습 환경), `train/out/`(생성 데이터·모델 산출물), `*.onnx` 는 커밋하지 않는다.
