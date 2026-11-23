package com.piimask.app.model;

import com.piimask.app.security.CurrentUser;
import com.piimask.app.support.ApiException;
import com.piimask.app.support.AuditService;
import com.piimask.app.support.Errors;
import com.piimask.app.support.Times;
import com.piimask.core.Span;
import com.piimask.model.ModelDetector;
import com.piimask.model.NameModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

/**
 * 이름 인식 모델(3단계) 불러오기와 켜기·임계값 설정. 모델 파일은 piimask.model.dir 폴더(model.onnx, vocab.txt, model.properties).
 * <ul>
 *   <li>기동 시 폴더가 있으면 불러온다. 실패해도 앱은 뜨고 모델만 꺼진다(오류는 안전한 메시지로만 보관)</li>
 *   <li>기동 때 불러온 모델 파일이 지난번(메타 DB 의 loaded_sha256)과 다르면 모델을 끄고 감사 로그에 남긴다.
 *       설정자가 화면에서 확인하고 다시 켜야 한다(파일만 바꿔 놓고 재시작해 새 모델이 몰래 쓰이는 것을 막음)</li>
 *   <li>기본은 꺼짐. 켜면 엔진에 "이름(모델)" 탐지기가 더해진다(EngineProvider.reload)</li>
 *   <li>다시 불러올 때 이전 모델은 닫지 않는다: 실행 중인 배치가 이전 엔진(이전 모델)을 끝까지 쓰기 때문</li>
 *   <li>불러온 모델의 버전·SHA-256 과 설정 변경은 메타 DB(model_setting)와 감사 로그에 남는다</li>
 * </ul>
 */
@Service
public class ModelService {

    private static final Logger log = LoggerFactory.getLogger(ModelService.class);

    public record Status(boolean available, String error, String name, String version, String sha256, Integer maxLength,
                         Double defaultThreshold, boolean enabled, Double threshold, Double effectiveThreshold,
                         String loadedAt, String updatedBy, String updatedAt, String modelDir, boolean active) {
    }

    private record Loaded(NameModel model, String error) {
    }

    static final double MIN_THRESHOLD = 0.05;
    static final double MAX_THRESHOLD = 0.99;

    private final JdbcTemplate jdbc;
    private final AuditService audit;
    private final Path dir;
    private final int threads;
    private final AtomicReference<Loaded> loaded = new AtomicReference<>(new Loaded(null, null));

    public ModelService(JdbcTemplate jdbc, AuditService audit,
                        @Value("${piimask.model.dir}") String dir,
                        @Value("${piimask.model.threads:2}") int threads) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.dir = Path.of(dir);
        this.threads = threads;
        jdbc.update("MERGE INTO model_setting(id) KEY(id) VALUES (1)");
        startup();
    }

    /** 기동 시 불러오기. 지난번과 다른 모델 파일이면 끈다 */
    void startup() {
        Object before = setting().get("LOADED_SHA256");
        load(false);
        NameModel m = loaded.get().model();
        if (m != null && before != null && !m.info().sha256().equalsIgnoreCase(before.toString())) {
            boolean wasOn = Boolean.TRUE.equals(setting().get("ENABLED"));
            jdbc.update("UPDATE model_setting SET enabled = FALSE, updated_by = ?, updated_at = CURRENT_TIMESTAMP WHERE id = 1",
                    CurrentUser.SYSTEM);
            audit.logAs(CurrentUser.SYSTEM, "MODEL_CHANGED", "model " + m.info().version() + " sha256 "
                    + m.info().sha256().substring(0, 12) + (wasOn ? " (모델 파일이 바뀌어 꺼짐)" : ""), "OK");
        }
    }

    /** 켜져 있고 모델이 있으면 탐지기, 아니면 null. filter: 이름 사전 예외어 적용(규칙 탐지기의 것) */
    public ModelDetector detector(BiFunction<String, List<Span>, List<Span>> filter) {
        NameModel m = loaded.get().model();
        Map<String, Object> s = setting();
        if (m == null || !Boolean.TRUE.equals(s.get("ENABLED"))) {
            return null;
        }
        Double th = validThreshold((Double) s.get("THRESHOLD"));
        return new ModelDetector(m, th != null ? th : m.info().threshold(), filter);
    }

    /** 메타 DB 를 직접 고친 값 때문에 엔진을 못 만들지 않도록, 범위 밖이면 모델 기본값을 쓴다 */
    private static Double validThreshold(Double th) {
        return th != null && th >= MIN_THRESHOLD && th <= MAX_THRESHOLD ? th : null;
    }

    public Status status() {
        Loaded l = loaded.get();
        Map<String, Object> s = setting();
        boolean enabled = Boolean.TRUE.equals(s.get("ENABLED"));
        Double th = validThreshold((Double) s.get("THRESHOLD"));
        NameModel.Info info = l.model() == null ? null : l.model().info();
        Double eff = info == null ? null : (th != null ? th : info.threshold());
        return new Status(info != null, l.error(),
                info == null ? null : info.name(), info == null ? null : info.version(), info == null ? null : info.sha256(),
                info == null ? null : info.maxLength(), info == null ? null : info.threshold(),
                enabled, th, eff, Times.fmt((java.sql.Timestamp) s.get("LOADED_AT")), (String) s.get("UPDATED_BY"),
                Times.fmt((java.sql.Timestamp) s.get("UPDATED_AT")), dir.toString(), enabled && info != null);
    }

    /** 켜기·끄기, 임계값(null 이면 모델 기본값). 호출자가 엔진을 다시 만든다 */
    public synchronized void update(boolean enabled, Double threshold) {
        if (threshold != null && validThreshold(threshold) == null) {
            throw ApiException.badRequest("임계값은 0.05~0.99 사이여야 합니다");
        }
        if (enabled && loaded.get().model() == null) {
            throw ApiException.conflict("불러온 모델이 없어 켤 수 없습니다");
        }
        jdbc.update("UPDATE model_setting SET enabled = ?, threshold = ?, updated_by = ?, updated_at = CURRENT_TIMESTAMP WHERE id = 1",
                enabled, threshold, CurrentUser.name());
        NameModel m = loaded.get().model();
        audit.log("MODEL_SETTING", "model " + (m == null ? "-" : m.info().version()) + " enabled=" + enabled
                + " threshold=" + (threshold == null ? "default" : threshold), "OK");
    }

    /** 모델 파일을 다시 읽는다(파일을 바꾼 뒤). 호출자가 엔진을 다시 만든다 */
    public synchronized Status reload() {
        load(true);
        Loaded l = loaded.get();
        if (l.model() == null) {
            audit.log("MODEL_RELOAD", "model -", "FAIL");
            throw ApiException.conflict("모델을 불러오지 못했습니다: " + l.error());
        }
        audit.log("MODEL_RELOAD", "model " + l.model().info().version(), "OK");
        return status();
    }

    private void load(boolean explicit) {
        if (!Files.exists(dir.resolve("model.properties")) || !Files.exists(dir.resolve("model.onnx"))) {
            loaded.set(new Loaded(null, "모델 폴더에 model.onnx·model.properties 가 없습니다"));
            if (explicit) {
                log.warn("이름 모델 파일 없음: {}", dir);
            }
            return;
        }
        try {
            NameModel m = NameModel.load(dir, threads);
            loaded.set(new Loaded(m, null));
            jdbc.update("UPDATE model_setting SET loaded_version = ?, loaded_sha256 = ?, loaded_at = CURRENT_TIMESTAMP WHERE id = 1",
                    m.info().version(), m.info().sha256());
            log.info("이름 모델 불러옴: {} ({})", m.info().version(), m.info().sha256().substring(0, 12));
        } catch (RuntimeException | LinkageError e) {
            // LinkageError: ONNX Runtime 네이티브 라이브러리를 못 읽은 경우. 앱은 모델 없이 뜬다.
            // 이전 모델은 유지하지 않는다(파일이 바뀌었는데 예전 모델로 도는 것을 막음).
            // 화면에는 우리 메시지 + 예외 유형만(원인 예외의 메시지에는 파일 경로 등이 들어 있을 수 있음)
            String msg = (e.getMessage() == null ? "" : e.getMessage().lines().findFirst().orElse("")) + " (" + Errors.codeOnly(e) + ")";
            loaded.set(new Loaded(null, msg.length() > 300 ? msg.substring(0, 300) : msg));
            log.warn("이름 모델을 불러오지 못함: {}", Errors.codeOnly(e));
        }
    }

    private Map<String, Object> setting() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM model_setting WHERE id = 1");
        return rows.isEmpty() ? Map.of() : rows.get(0);
    }
}
