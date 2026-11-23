package com.piimask.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.piimask.core.EntityType;
import com.piimask.core.Span;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 학습된 모델 폴더(-PmodelDir, 기본 train/out/model)가 있을 때만 돈다. 모델 파일은 저장소에 없다.
 * Python ONNX 예측(model-golden.jsonl, 가짜 문장)과 Java 예측이 같은지, 긴 문장 창 나누기, 무결성 검사를 본다.
 */
class NameModelTest {

    static Path dir;
    static NameModel model;

    @BeforeAll
    static void load() {
        dir = Path.of(System.getProperty("piimask.model.dir", "train/out/model"));
        assumeTrue(Files.exists(dir.resolve("model.properties")) && Files.exists(dir.resolve("model.onnx")),
                "모델 폴더 없음: 모델 테스트 건너뜀");
        model = NameModel.load(dir, 2);
    }

    @AfterAll
    static void close() {
        if (model != null) {
            model.close();
        }
    }

    @Test
    void matches_python_onnx_predictions() throws Exception {
        Path golden = dir.resolve("model-golden.jsonl");
        assumeTrue(Files.exists(golden));
        ObjectMapper om = new ObjectMapper();
        List<String> texts = new ArrayList<>();
        List<String> want = new ArrayList<>();
        for (String line : Files.readAllLines(golden, StandardCharsets.UTF_8)) {
            JsonNode j = om.readTree(line);
            String text = j.get("text").asText();
            texts.add(text);
            StringBuilder sb = new StringBuilder();
            // 골든은 파이썬 문자(코드포인트) 위치. 비BMP 문자가 있으면 UTF-16 위치와 다르다
            j.get("spans").forEach(s -> sb.append(text.offsetByCodePoints(0, s.get(0).asInt())).append('-')
                    .append(text.offsetByCodePoints(0, s.get(1).asInt())).append(' '));
            want.add(sb.toString());
        }
        List<List<int[]>> got = model.predictAll(texts, model.info().threshold());
        int same = 0;
        List<Integer> diff = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            StringBuilder sb = new StringBuilder();
            got.get(i).forEach(s -> sb.append(s[0]).append('-').append(s[1]).append(' '));
            if (sb.toString().equals(want.get(i))) {
                same++;
            } else {
                diff.add(i + 1);
            }
        }
        System.out.println("Java/Python ONNX 예측 일치 " + same + "/" + texts.size() + ", 다른 줄 " + diff);
        // 경계값 근처 확률은 배치 패딩·부동소수 차이로 갈릴 수 있다
        assertTrue(same >= texts.size() * 0.99, "일치 " + same + "/" + texts.size() + " 다른 줄 " + diff);
    }

    @Test
    void batch_and_single_agree() {
        List<String> texts = List.of("네 고객님 성함이 어떻게 되세요", "본인 확인 감사합니다 다른 문의 있으세요",
                "아 그건 지점에 문의해 보세요", "결제일은 매달 십오일입니다");
        List<List<int[]>> batch = model.predictAll(texts, 0.5);
        for (int i = 0; i < texts.size(); i++) {
            assertEquals(str(model.predict(texts.get(i), 0.5)), str(batch.get(i)));
        }
    }

    @Test
    void long_text_uses_sliding_windows() {
        String unit = "상담 내용 기록입니다 다음 안내 사항을 확인해 주세요 ";
        String text = unit.repeat(40);
        assertTrue(model.tokenizer().tokenize(text).size() > model.info().maxLength() * 3);
        List<int[]> spans = model.predict(text, 0.5);
        for (int[] s : spans) {
            assertTrue(0 <= s[0] && s[0] < s[1] && s[1] <= text.length());
        }
        // 창 경계마다 결과가 크게 바뀌지 않는다: 같은 문장 반복이므로 앞 절반과 뒤 절반의 스팬 수가 비슷하다
        long first = spans.stream().filter(s -> s[0] < text.length() / 2).count();
        long second = spans.size() - first;
        assertTrue(Math.abs(first - second) <= 3, "앞 " + first + " 뒤 " + second);
    }

    /** 이름이 든 문장을 길게 이어 붙여도(창 여러 개) 문장 하나씩 잰 결과와 거의 같아야 한다(창 경계 오탐·끊김 확인) */
    @Test
    void sliding_windows_match_single_sentence_results() {
        List<String> units = List.of("네 남궁별솔 고객님 맞으시죠 ", "어머니 성함은 황보다결이고요 ", "아 그 결제 건은 취소됐습니다 ",
                "편 이 솔 이렇게 한 자씩이요 ", "지금 바로 처리해 드릴게요 ");
        StringBuilder sb = new StringBuilder();
        List<int[]> want = new ArrayList<>();
        for (int r = 0; r < 12; r++) {
            for (String u : units) {
                int base = sb.length();
                for (int[] s : model.predict(u, 0.5)) {
                    want.add(new int[]{base + s[0], base + s[1]});
                }
                sb.append(u);
            }
        }
        String text = sb.toString();
        assertTrue(model.tokenizer().tokenize(text).size() > model.info().maxLength() * 4);
        List<int[]> got = model.predict(text, 0.5);
        int same = 0;
        for (int[] w : want) {
            if (got.stream().anyMatch(g -> g[0] == w[0] && g[1] == w[1])) {
                same++;
            }
        }
        System.out.println("긴 문장 창 나누기: 문장별 스팬 " + want.size() + "개 중 같은 스팬 " + same + "개, 긴 문장 스팬 " + got.size() + "개");
        assertTrue(same >= want.size() * 0.9, "같은 스팬 " + same + "/" + want.size());
        assertTrue(got.size() <= want.size() * 1.1 + 2, "긴 문장에서 늘어난 스팬: " + got.size());
    }

    /** 이름 사전의 예외어가 모델 스팬에도 적용된다(반복 오탐을 예외 사전으로 막음) */
    @Test
    void exception_words_filter_model_spans() {
        String text = "네 남궁별솔 고객님 맞으시죠";
        List<int[]> raw = model.predict(text, 0.5);
        assumeTrue(!raw.isEmpty(), "이 모델은 예시 문장에서 이름을 잡지 않음");
        String word = text.substring(raw.get(0)[0], raw.get(0)[1]);
        com.piimask.core.detect.NameRuleDetector rules = new com.piimask.core.detect.NameRuleDetector(
                com.piimask.core.dict.NameDictionary.builtIn().withUser(List.of(word), List.of()), true);
        ModelDetector plain = new ModelDetector(model, 0.5);
        ModelDetector filtered = new ModelDetector(model, 0.5, rules::applyExceptions);
        assertFalse(plain.detect(text).isEmpty());
        assertTrue(filtered.detect(text).stream().noneMatch(s -> s.start() == raw.get(0)[0] && s.end() == raw.get(0)[1]));
    }

    @Test
    void bad_threshold_in_properties_is_rejected(@TempDir Path tmp) throws Exception {
        for (String f : List.of("model.onnx", "vocab.txt", "model.properties")) {
            Files.copy(dir.resolve(f), tmp.resolve(f));
        }
        String props = Files.readString(tmp.resolve("model.properties"));
        Files.writeString(tmp.resolve("model.properties"), props.replaceAll("threshold=[0-9.]+", "threshold=1.5"));
        assertThrows(IllegalStateException.class, () -> NameModel.load(tmp, 1));
        Files.writeString(tmp.resolve("model.properties"), props);
        if (props.contains("vocabSha256=")) {
            Files.writeString(tmp.resolve("vocab.txt"), Files.readString(tmp.resolve("vocab.txt")) + "추가\n");
            assertThrows(IllegalStateException.class, () -> NameModel.load(tmp, 1));
        }
    }

    @Test
    void empty_and_blank() {
        assertEquals(List.of(), model.predict("", 0.5));
        assertEquals(List.of(), new ModelDetector(model, 0.5).detect("   "));
    }

    @Test
    void detector_emits_name_spans() {
        ModelDetector d = new ModelDetector(model, model.info().threshold());
        assertEquals(EntityType.NAME, d.type());
        assertEquals("이름(모델)", d.name());
        for (Span s : d.detect("네 고객님 오늘 결제 건으로 전화 주셨죠")) {
            assertEquals(ModelDetector.NAME, s.detector());
        }
        assertThrows(IllegalArgumentException.class, () -> new ModelDetector(model, 0));
        assertThrows(IllegalArgumentException.class, () -> new ModelDetector(model, 1));
    }

    @Test
    void tampered_model_is_rejected(@TempDir Path tmp) throws Exception {
        for (String f : List.of("model.onnx", "vocab.txt", "model.properties")) {
            Files.copy(dir.resolve(f), tmp.resolve(f));
        }
        String props = Files.readString(tmp.resolve("model.properties"));
        Files.writeString(tmp.resolve("model.properties"), props.replaceAll("sha256=[0-9a-f]+", "sha256=" + "0".repeat(64)));
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> NameModel.load(tmp, 1));
        assertTrue(e.getMessage().contains("SHA-256"));
        Files.writeString(tmp.resolve("model.properties"), props.replace("labels=O,B-PER,I-PER", "labels=O,B-X,I-X"));
        assertThrows(IllegalStateException.class, () -> NameModel.load(tmp, 1));
    }

    @Test
    void throughput() {
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            texts.add("네 고객님 " + i + "번 문의 건 확인해 드릴게요 잠시만 기다려 주세요");
        }
        model.predictAll(texts.subList(0, 20), 0.5); // 예열
        long t0 = System.nanoTime();
        for (String t : texts) {
            model.predict(t, 0.5);
        }
        double one = texts.size() / ((System.nanoTime() - t0) / 1e9);
        t0 = System.nanoTime();
        model.predictAll(texts, 0.5);
        double batch = texts.size() / ((System.nanoTime() - t0) / 1e9);
        System.out.printf("처리량(Java, 2스레드): 한 문장씩 %.0f 문장/초, 16개 배치 %.0f 문장/초%n", one, batch);
        assertFalse(Double.isNaN(one));
    }

    private static String str(List<int[]> spans) {
        StringBuilder sb = new StringBuilder();
        spans.forEach(s -> sb.append(s[0]).append('-').append(s[1]).append(' '));
        return sb.toString();
    }
}
