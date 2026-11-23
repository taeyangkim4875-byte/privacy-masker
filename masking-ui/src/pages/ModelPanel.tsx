import { useEffect, useState } from 'react'
import { api, type ModelStatus } from '../api'
import type { Notify } from '../App'

/** 이름 인식 모델(3단계): 불러온 모델 버전·SHA-256, 켜기·임계값, 다시 불러오기. 설정자 전용 화면(이름 사전) 아래에 둔다 */
export default function ModelPanel({ notify }: { notify: Notify }) {
  const [s, setS] = useState<ModelStatus | null>(null)
  const [threshold, setThreshold] = useState('')
  const [busy, setBusy] = useState(false)

  const apply = (m: ModelStatus) => {
    setS(m)
    setThreshold(m.threshold === null ? '' : String(m.threshold))
  }
  useEffect(() => {
    api.model().then(apply).catch((e: Error) => notify({ kind: 'bad', text: e.message }))
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  const run = async (f: () => Promise<ModelStatus>, ok: string) => {
    setBusy(true)
    try {
      apply(await f())
      notify({ kind: 'ok', text: ok })
    } catch (e) {
      notify({ kind: 'bad', text: (e as Error).message })
    } finally {
      setBusy(false)
    }
  }

  const parsed = threshold.trim() === '' ? null : Number(threshold)
  const badThreshold = parsed !== null && (Number.isNaN(parsed) || parsed < 0.05 || parsed > 0.99)

  return (
    <div className="panel" style={{ marginTop: 16 }}>
      <h2>이름 인식 모델</h2>
      <p className="muted small" style={{ marginTop: 0 }}>
        규칙이 놓치는 단서 없는 이름을 잡는 보조 탐지기(&ldquo;이름(모델)&rdquo;)입니다. 기본은 꺼져 있습니다. 가짜 합성 데이터로만 학습했으므로,
        사내 실데이터로 측정하기 전에는 미리보기로 오탐을 확인한 뒤 켜세요. 켜면 탐지 테스트·미리보기에 바로, 배치는 다음 실행부터 반영됩니다.
      </p>
      {!s ? (
        <p className="muted">불러오는 중…</p>
      ) : (
        <>
          <div className="table-wrap">
            <table>
              <tbody>
                <tr><th>상태</th><td>{s.active ? '사용 중' : s.available ? '불러옴(꺼짐)' : '모델 없음'}</td></tr>
                {!s.available && s.error && <tr><th>사유</th><td className="small">{s.error}</td></tr>}
                <tr><th>모델 폴더</th><td className="mono small">{s.modelDir}</td></tr>
                {s.available && (
                  <>
                    <tr><th>버전</th><td className="mono">{s.version}</td></tr>
                    <tr><th>SHA-256</th><td className="mono small" style={{ wordBreak: 'break-all' }}>{s.sha256}</td></tr>
                    <tr><th>임계값</th><td>{s.effectiveThreshold}{s.threshold === null && ' (모델 기본값)'}</td></tr>
                    <tr><th>불러온 시각</th><td className="small muted">{s.loadedAt}</td></tr>
                  </>
                )}
                {s.updatedBy && <tr><th>마지막 변경</th><td className="small">{s.updatedBy} · {s.updatedAt}</td></tr>}
              </tbody>
            </table>
          </div>
          <div className="btn-row" style={{ marginTop: 12, alignItems: 'flex-end', flexWrap: 'wrap' }}>
            <div className="field" style={{ margin: 0 }}>
              <label htmlFor="m-th">임계값(0.05~0.99, 비우면 모델 기본값 {s.defaultThreshold ?? '-'})</label>
              <input id="m-th" className="input" style={{ width: 120 }} inputMode="decimal" value={threshold}
                     onChange={(e) => setThreshold(e.target.value)} disabled={!s.available} />
            </div>
            <button className="btn primary" disabled={busy || !s.available || badThreshold}
                    onClick={() => run(() => api.updateModel(true, parsed), '이름 인식 모델을 켰습니다')}>
              {s.enabled ? '임계값 저장' : '켜기'}
            </button>
            {s.enabled && (
              <button className="btn" disabled={busy}
                      onClick={() => run(() => api.updateModel(false, s.threshold), '이름 인식 모델을 껐습니다')}>
                끄기
              </button>
            )}
            <button className="btn" disabled={busy}
                    onClick={() => run(() => api.reloadModel(), '모델 파일을 다시 불러왔습니다')}>
              파일 다시 불러오기
            </button>
          </div>
        </>
      )}
    </div>
  )
}
