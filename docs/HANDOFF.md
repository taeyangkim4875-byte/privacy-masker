# 인수인계: 3단계 마무리부터 (2026-12-04 기준)

이 프로젝트를 이어받는 에이전트용 문서. 먼저 `CLAUDE.md`(규칙·작업 방식)와 `docs/PLAN.md`(계획·"현재 진행 상황" 표)를 읽는다.
이 문서는 그 둘에 없는 **지금 상태, 막힌 곳, 다음 할 일**만 적는다. 이 문서와 PLAN 이 다르면 실제 코드·파일을 확인하고 PLAN 을 고친다.

## 1. 한눈에 보는 상태

| 단계 | 상태 |
| --- | --- |
| 1단계 MVP (T1~T10) | 완료·커밋. 미검증: 개발 서버 MariaDB 연동, Linux 실행 |
| 2단계 (ITN·이름 사전·점수화·화자 문맥·교정 피드백) | 완료·커밋 |
| 3-1 모델 보류셋 / 3-2 합성 데이터 생성기 | 완료·커밋 |
| 3-3 학습·ONNX·INT8 | 스크립트 완성. **2차 학습 미완료**(아래 3절) |
| 3-4 `masking-model` (WordPiece 토크나이저·ONNX 추론·`ModelDetector`) | 코드·테스트 완성, WIP 커밋 `39c31e0` |
| 3-5 앱 통합 (`/api/model`·`model_setting`·UI `ModelPanel`) | 코드·테스트 완성, WIP 커밋 `39c31e0` |
| 3단계 완료 기준 | 미충족 (보류셋 측정 전, Precision 문제) |
| 4단계 패키징·보안·운영 | 미착수 |

`39c31e0` 은 리뷰 전 WIP 커밋이다. code-reviewer 리뷰를 아직 거치지 않았다(5절).

## 2. 빌드·테스트 (이 PC 특이사항)

```
gradlew.bat :masking-core:test :masking-model:test :masking-app:test -PskipUi "-Dorg.gradle.jvmargs=-Dfile.encoding=COMPAT"
```
- 사용자 폴더가 한글(`C:\Users\김태양`)이면 `-Dfile.encoding=COMPAT` 이 없을 때 `ClassNotFoundException: GradleWorkerMain` 으로 테스트 JVM 이 죽는다(README 에도 있음)
- 2026-11-23 기준 위 세 모듈 테스트 전부 통과
- `ModelApiTest` 의 모델 있는 경우 테스트는 `train/out/model/` 이 있을 때만 돈다(없으면 건너뜀)
- 이 PC 의 시스템 `python` 은 PATH 에 없다. 학습 환경은 `train/.venv/Scripts/python.exe`(Python 3.11.9)
- 학습 환경 패키지: torch 2.15.0+cpu, transformers 4.57.6, tokenizers 0.22.2, onnx 1.23.2, onnxruntime 1.31.1, optimum 2.1.0, numpy 2.4.6

## 3. 모델 학습 현황 (가장 중요)

### 파일 (`train/out/`, 커밋 안 함)
| 파일 | 내용 |
| --- | --- |
| `model/` | **지금 앱이 쓰는 모델 = 1차 학습본**(버전 `20261029-fbb7d070`, sha256 `fbb7d070…`) |
| `model-run1/` | 1차 학습본 백업(`model/` 과 동일) |
| `model-fp32.onnx` | 10/29 끊긴 2차 학습의 잔재. **쓰지 말 것**(평가하면 거의 무작위) |
| `checkpoint.pt` | 11/27 2차 학습 중간 저장(step 1400/2500). 이 PC 에만 있음 |
| `synth-train.jsonl` / `synth-dev.jsonl` | 학습 데이터. `python train/gen_synth.py`(인자 없이)로 다시 만들면 바이트까지 같다(sha256 `2acfd423…` / `e7d1f90b…`) |

### 1차 모델 개발셋 결과 (임계값 0.5)
- Recall: 개발셋 전부 1.000 (단서 없는 이름 포함. 규칙은 단서 없는 이름 0.000)
- Precision: `names-handwritten.txt` 0.720(오탐 33), `names-probe-negative.txt` 이름 없는 326문장 중 **오탐 84**
- 임계값을 올려도 해결 안 됨: 0.98 에서도 probe-negative 오탐 31
- 규칙+모델 결합 시 probe-negative 오탐 95 (규칙 14 + 모델)

### 오탐 원인 (분석 완료)
모델이 "이름처럼 생겼나"가 아니라 **문장 틀**을 보고 판단한다. `X인데요`, `X라는/X이란 게`, `X한테`, `저는 X` 자리에 오면
"배송·정산·현대카드·인천·도서관" 같은 일반어·지명·카드사명도 이름으로 잡는다.

### 2차 학습 (미완료)
- 이전 작업자가 1차 오탐을 보고 생성기에 하드 네거티브 `negative_short`(템플릿 89종, `list:WORD` 990개)를 추가했다. 현재 학습 데이터에 이미 반영됨(약 3,400문장)
- 이 데이터로 2차 학습을 두 번 시도했으나 **이 PC 메모리 부족으로 두 번 다 중간에 죽었다**(10/29 step 2000, 11/27 step 1500)
- 사용자가 다른 PC 에서 학습할 예정. 실행 절차는 6절

### 평가할 때 주의 (개발셋 점수가 부풀려짐)
개발셋 오탐 단어 98개 중 **73개가 학습 목록(`list:WORD` 등)에 이미 들어 있다.** 2차 모델의 개발셋 오탐이 크게 줄어도 일반화의 증거가 아니다.
진짜 지표는 **학습 목록에 없는 다음 25개 단어**의 오탐이 줄었는지다. 따로 떼어 보고할 것:

```
경고 경조사 공용 국외 지인 지정 명세 반장 상조 수령 야간 연납 이장 하나은행 현대카드
조장 지연 지원 하나 현재 고생 하루 소포 유선 도서관
```
- 이 25개를 `templates.txt` 에 추가하지 말 것(그러면 이 지표도 오염된다). 새 일반어가 필요하면 평가셋을 보지 않은 작성자가 쓴다(`train/README.md` 규칙)
- 2차 모델은 Recall 이 떨어질 수 있다: "민수인데요"(이름)와 "배송인데요"(일반어)는 틀이 같다. given·self_intro 계열 Recall 을 1차와 비교할 것

## 4. 다음 할 일 (순서대로)

1. **2차 모델 받기**: 다른 PC 에서 만든 `train/out/model/` 을 이 저장소의 같은 자리에 둔다(1차는 `model-run1/` 에 백업돼 있음)
2. **개발셋 비교**: 1차 vs 2차
   - `train/.venv/Scripts/python train/sweep.py` (임계값별, 개발셋만)
   - `train/.venv/Scripts/python train/sweep.py --show-fp names-probe-negative.txt --threshold 0.5` (오탐 예시)
   - Java 쪽: `gradlew.bat :masking-model:test ... "-Dorg.gradle.jvmargs=-Dfile.encoding=COMPAT"` → `masking-model/build/model-eval-dev.txt`(규칙만/모델만/규칙+모델)
   - 위 25개 단어 오탐 수를 따로 보고
3. **오탐이 여전히 많으면 후처리 결합**(코드 변경 → 계획을 먼저 보여주고 승인받는다). 후보:
   - 모델 스팬에 규칙 쪽 필터 적용 확대: 지금은 `NameRuleDetector.applyExceptions`(예외 사전)만 적용. `non-person-words.txt`·비이름 음절·이름 음절 점수를 모델 스팬에도 거는 방안
   - 모델 확률과 규칙 이름 점수를 함께 보는 게이트(예: 성씨로 시작하지 않는 2음절 스팬은 높은 확률만)
   - Recall 우선 원칙(`CLAUDE.md`)을 지킬 것. 필터마다 개발셋 Recall 변화를 함께 보고
4. **학습 설정 확정 후 보류셋 한 번만 측정**: `train_ner.py --eval-only --holdout` 및 `gradlew.bat :masking-model:test --tests "*ModelEvalTest*" -Pholdout=true -PskipUi "-Dorg.gradle.jvmargs=-Dfile.encoding=COMPAT"`(임계값은 `-PevalThreshold=0.9` 처럼). 보류셋을 보고 규칙·템플릿·임계값을 고치지 않는다. 비교 기준: 규칙 베이스라인 **R 0.437 / P 0.969**(`names-holdout-model.txt`, PLAN 3단계 표)
5. **처리량 측정**: CPU 문장/초 기록(3단계 완료 기준). 3-5 의 "처리량 측정"도 아직 안 됨
6. **리뷰 → 커밋 → PLAN 갱신**: `39c31e0` 포함 3-3~3-5 전체를 리뷰. PLAN 의 3-3/3-4/3-5 체크박스, 3단계 완료 기준, "현재 진행 상황" 표(10/23 기준이라 3단계 행 갱신 필요)
7. 실데이터 평가셋은 보안 승인 대기. 승인되면 평가셋만 바꿔 다시 측정(PLAN 3단계 "실데이터 없이 먼저 하는 작업")

그다음 4단계(PLAN "4단계: 패키징·보안·운영"). PLAN 맨 아래 "검증 중 찾은 앱 쪽 후속 과제" 목록도 미해결이다.

## 5. 작업 방식 메모

- `CLAUDE.md` 는 "구현 후 `code-reviewer` 에이전트로 리뷰"라고 하지만 저장소에 `.claude/agents/code-reviewer.md` 는 없다. 읽기 전용 리뷰 에이전트를 띄우고 PLAN 의 고정 점검 항목(원문 유출 경로, 원천 DB 쓰기 여부, 테스트 누락)을 준다
- 커밋 메시지 형식: `feat(3단계): …`, `test(3단계): …`, 끝에 Co-Authored-By 줄
- 모델 파일(`*.onnx`)·`train/out/`·`train/.venv/`·`data/` 는 커밋하지 않는다(.gitignore)
- 이 PC 에서 긴 학습을 돌리면 메모리 부족으로 죽는다. 꼭 이 PC 에서 해야 하면 `--resume --threads 4` 로 체크포인트에서 이어 간다(`--batch` 를 바꾸면 체크포인트를 못 쓴다)

## 6. 다른 PC 에서 2차 학습 돌리는 절차

```
git clone https://github.com/taeyangkim4875-byte/privacy-masker.git && cd privacy-masker
py -3.11 -m venv train\.venv            # Linux: python3.11 -m venv train/.venv
train\.venv\Scripts\python -m pip install torch==2.15.0 transformers==4.57.6 tokenizers==0.22.2 onnx==1.23.2 onnxruntime==1.31.1 optimum==2.1.0 numpy==2.4.6
$env:PYTHONIOENCODING="utf-8"; $env:PYTHONUNBUFFERED="1"
train\.venv\Scripts\python train\gen_synth.py                     # sha256 2acfd423… / e7d1f90b… 확인
train\.venv\Scripts\python train\train_ner.py --resume *> train\out\train-log-run2b.txt
```
- 첫 실행에 Hugging Face 에서 기반 모델을 받는다(인터넷 필요). CPU 학습, 12코어 약 55분, 200단계마다 체크포인트
- 끊기면 같은 명령 재실행(이어 감). 메모리 부족이면 `--threads 4` 추가, 그래도 안 되면 체크포인트 지우고 `--batch 16 --threads 4`
- 하지 말 것: 코드·템플릿·평가셋 수정, `--holdout`, 학습 인자 변경, commit/push
- 완료 확인: 로그에 `epoch 2 dev(...)` 와 평가 결과, `model.json` 의 `createdAt` 이 당일이고 `sha256` 이 `fbb7d070…` 이 아님
- 결과물: `train/out/model/` 폴더 전체(zip) + `eval-report-dev.txt` + 로그 마지막 30줄
