package com.piimask.app.model;

import com.piimask.app.dict.EngineProvider;
import com.piimask.app.security.AccountService;
import com.piimask.app.security.Role;
import com.piimask.app.security.UserRepository;
import com.piimask.model.ModelDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 이름 인식 모델 설정 API: 모델이 없을 때와 있을 때(학습 산출물 폴더가 있을 때만), 엔진 반영, 메타 DB·감사 기록 */
class ModelApiTest {

    static RequestPostProcessor conf() {
        return user("model-conf").roles(Role.CONFIGURER.name());
    }

    static void ensureUser(UserRepository users) {
        if (users.findByUsername("model-conf").isEmpty()) {
            users.insert("model-conf", "{noop}unused", "model-conf", EnumSet.of(Role.CONFIGURER), AccountService.LOCAL);
        }
        // 로그인 필터가 요청마다 app_user 를 확인하므로 감사자 계정도 메타 DB 에 있어야 한다
        if (users.findByUsername("model-aud").isEmpty()) {
            users.insert("model-aud", "{noop}unused", "model-aud", EnumSet.of(Role.AUDITOR), AccountService.LOCAL);
        }
    }

    @Nested
    @SpringBootTest(properties = {"piimask.data-dir=./build/test-data/model-none", "piimask.model.dir=./build/no-such-model"})
    @AutoConfigureMockMvc
    class WithoutModel {

        @Autowired
        MockMvc mvc;
        @Autowired
        UserRepository users;
        @Autowired
        EngineProvider engines;

        @BeforeEach
        void setUp() {
            ensureUser(users);
        }

        @Test
        void app_runs_without_model_and_cannot_enable() throws Exception {
            mvc.perform(get("/api/model").with(conf())).andExpect(status().isOk())
                    .andExpect(jsonPath("$.available").value(false))
                    .andExpect(jsonPath("$.enabled").value(false))
                    .andExpect(jsonPath("$.active").value(false));
            mvc.perform(put("/api/model").with(conf()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"enabled\":true}")).andExpect(status().isConflict());
            mvc.perform(post("/api/model/reload").with(conf()).with(csrf())).andExpect(status().isConflict());
            assertFalse(engines.current().detectors().stream().anyMatch(d -> d instanceof ModelDetector));
        }
    }

    @Nested
    @SpringBootTest(properties = {"piimask.data-dir=./build/test-data/model-on",
            "piimask.model.dir=${piimask.test.model.dir:./build/no-such-model}"})
    @AutoConfigureMockMvc
    class WithModel {

        @Autowired
        MockMvc mvc;
        @Autowired
        UserRepository users;
        @Autowired
        EngineProvider engines;
        @Autowired
        JdbcTemplate meta;
        @Autowired
        ModelService models;

        @BeforeEach
        void setUp() {
            assumeTrue(models.status().available(), "학습된 모델 폴더 없음: 건너뜀");
            ensureUser(users);
        }

        @Test
        void enable_threshold_and_disable() throws Exception {
            String sha = models.status().sha256();
            assertEquals(sha, meta.queryForObject("SELECT loaded_sha256 FROM model_setting WHERE id = 1", String.class));

            mvc.perform(put("/api/model").with(conf()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"enabled\":true,\"threshold\":0.9}")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.active").value(true))
                    .andExpect(jsonPath("$.effectiveThreshold").value(0.9));
            ModelDetector md = (ModelDetector) engines.current().detectors().stream()
                    .filter(d -> d instanceof ModelDetector).findFirst().orElseThrow();
            assertEquals(0.9, md.threshold());
            assertEquals("model-conf", meta.queryForObject("SELECT updated_by FROM model_setting WHERE id = 1", String.class));
            String audit = meta.queryForObject("SELECT target FROM audit_log WHERE action = 'MODEL_SETTING' ORDER BY id DESC LIMIT 1", String.class);
            assertTrue(audit.contains(models.status().version()) && audit.contains("enabled=true"), audit);

            mvc.perform(put("/api/model").with(conf()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"enabled\":true,\"threshold\":1.5}")).andExpect(status().isBadRequest());
            mvc.perform(post("/api/model/reload").with(conf()).with(csrf())).andExpect(status().isOk())
                    .andExpect(jsonPath("$.sha256").value(sha));
            assertTrue(engines.current().detectors().stream().anyMatch(d -> d instanceof ModelDetector));

            mvc.perform(put("/api/model").with(conf()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"enabled\":false}")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.active").value(false));
            assertFalse(engines.current().detectors().stream().anyMatch(d -> d instanceof ModelDetector));
            assertTrue(Files.isDirectory(Path.of(models.status().modelDir())));
        }

        @Test
        void auditor_can_view_but_not_change() throws Exception {
            RequestPostProcessor auditor = user("model-aud").roles(Role.AUDITOR.name());
            mvc.perform(get("/api/model").with(auditor)).andExpect(status().isOk());
            mvc.perform(put("/api/model").with(auditor).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"enabled\":true}")).andExpect(status().isForbidden());
        }
    }

    /** 모델 폴더를 복사해 파일을 바꿔 본다: 기동 시 다른 모델이면 꺼짐, 다시 불러오기 실패 시 엔진에서 빠짐 */
    @Nested
    @SpringBootTest(properties = "piimask.data-dir=./build/test-data/model-copy")
    @AutoConfigureMockMvc
    class WithCopiedModel {

        static final Path COPY = Path.of("build/test-data/model-copy-files");

        @org.springframework.test.context.DynamicPropertySource
        static void props(org.springframework.test.context.DynamicPropertyRegistry r) throws Exception {
            Path src = Path.of(System.getProperty("piimask.test.model.dir", "./build/no-such-model"));
            Files.createDirectories(COPY);
            if (Files.exists(src.resolve("model.properties"))) {
                for (String f : new String[]{"model.onnx", "vocab.txt", "model.properties"}) {
                    Files.copy(src.resolve(f), COPY.resolve(f), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            r.add("piimask.model.dir", () -> COPY.toString());
        }

        @Autowired
        MockMvc mvc;
        @Autowired
        UserRepository users;
        @Autowired
        EngineProvider engines;
        @Autowired
        JdbcTemplate meta;
        @Autowired
        ModelService models;

        @BeforeEach
        void setUp() {
            assumeTrue(models.status().available(), "학습된 모델 폴더 없음: 건너뜀");
            ensureUser(users);
        }

        @Test
        void changed_model_file_at_startup_turns_model_off() throws Exception {
            mvc.perform(put("/api/model").with(conf()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"enabled\":true}")).andExpect(status().isOk());
            int before = meta.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = 'MODEL_CHANGED'", Integer.class);
            // 지난번 기동 때 다른 모델이었던 것처럼 기록을 바꾸고 기동 절차를 다시 탄다
            meta.update("UPDATE model_setting SET loaded_sha256 = ? WHERE id = 1", "0".repeat(64));
            models.startup();
            engines.reload();
            assertFalse(models.status().enabled());
            assertFalse(engines.current().detectors().stream().anyMatch(d -> d instanceof ModelDetector));
            assertEquals(before + 1, meta.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = 'MODEL_CHANGED'", Integer.class));
            String target = meta.queryForObject("SELECT target FROM audit_log WHERE action = 'MODEL_CHANGED' ORDER BY id DESC LIMIT 1", String.class);
            assertTrue(target.contains(models.status().version()) && target.contains("꺼짐"), target);
        }

        @Test
        void failed_reload_removes_model_from_engine() throws Exception {
            mvc.perform(put("/api/model").with(conf()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"enabled\":true}")).andExpect(status().isOk());
            assertTrue(engines.current().detectors().stream().anyMatch(d -> d instanceof ModelDetector));
            Path props = COPY.resolve("model.properties");
            String original = Files.readString(props);
            try {
                Files.writeString(props, original.replaceAll("sha256=[0-9a-f]+", "sha256=" + "0".repeat(64)));
                mvc.perform(post("/api/model/reload").with(conf()).with(csrf())).andExpect(status().isConflict());
                assertFalse(engines.current().detectors().stream().anyMatch(d -> d instanceof ModelDetector));
                mvc.perform(get("/api/model").with(conf())).andExpect(jsonPath("$.available").value(false))
                        .andExpect(jsonPath("$.error").isNotEmpty());
            } finally {
                Files.writeString(props, original);
                models.reload();
                engines.reload();
            }
        }
    }
}
