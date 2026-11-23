package com.piimask.model;

import com.piimask.core.DetectionContext;
import com.piimask.core.EntityType;
import com.piimask.core.MaskingEngine;
import com.piimask.core.Span;
import com.piimask.core.dialog.DialogTracker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 규칙만 / 모델만 / 규칙+모델 의 이름 Recall·Precision(masking-core 평가셋, 겹치면 맞음 — NameEvalTest 와 같은 기준).
 * 개발용 평가셋은 항상, 보류셋은 -Pholdout=true 일 때만 잰다(학습 설정을 정한 뒤 한 번만). 결과는 출력만 하고 단정하지 않는다.
 * 대화 형식 파일은 고객 발화만, 규칙에는 화자 문맥을 붙인다(모델은 문맥을 쓰지 않음).
 */
class ModelEvalTest {

    record Sample(int line, String section, String text, List<int[]> gold, DetectionContext ctx) {
    }

    static final class Score {
        int tp, gold, correct, pred;

        void add(List<int[]> g, List<Span> p) {
            gold += g.size();
            pred += p.size();
            for (int[] x : g) {
                if (p.stream().anyMatch(s -> s.start() < x[1] && x[0] < s.end())) {
                    tp++;
                }
            }
            for (Span s : p) {
                if (g.stream().anyMatch(x -> s.start() < x[1] && x[0] < s.end())) {
                    correct++;
                }
            }
        }

        @Override
        public String toString() {
            return String.format("R %.3f (%d/%d) P %.3f (%d/%d)", gold == 0 ? 1.0 : (double) tp / gold, tp, gold,
                    pred == 0 ? 1.0 : (double) correct / pred, correct, pred);
        }
    }

    static final Set<EntityType> NAME = Set.of(EntityType.NAME);
    static NameModel model;
    static Path evalDir;

    @BeforeAll
    static void load() {
        Path dir = Path.of(System.getProperty("piimask.model.dir", "train/out/model"));
        evalDir = Path.of(System.getProperty("piimask.eval.dir", "masking-core/src/test/resources/eval"));
        assumeTrue(Files.exists(dir.resolve("model.properties")) && Files.isDirectory(evalDir), "모델 폴더 없음: 건너뜀");
        model = NameModel.load(dir, 4);
    }

    @AfterAll
    static void close() {
        if (model != null) {
            model.close();
        }
    }

    @Test
    void report() throws Exception {
        boolean holdout = Boolean.getBoolean("piimask.eval.holdout");
        double th = Double.parseDouble(System.getProperty("piimask.eval.threshold", String.valueOf(model.info().threshold())));
        MaskingEngine rules = MaskingEngine.withDefaults();
        ModelDetector md = new ModelDetector(model, th);
        MaskingEngine modelOnly = new MaskingEngine(List.of(md), false);
        MaskingEngine both = rules.with(List.of(md));
        Map<String, Boolean> sets = new LinkedHashMap<>();
        sets.put("names-handwritten.txt", false);
        sets.put("names-dialog.txt", true);
        sets.put("names-dialog-dev2.txt", true);
        sets.put("names-probe-negative.txt", false);
        if (holdout) {
            sets.put("names-holdout-model.txt", false);
            sets.put("names-holdout2.txt", false);
            sets.put("names-holdout.txt", false);
            sets.put("names-holdout-dialog.txt", true);
        }
        StringBuilder out = new StringBuilder("모델 " + model.info().version() + " 임계값 " + th
                + (holdout ? " (보류셋 포함)" : " (개발용만)") + "\n규칙만 | 모델만 | 규칙+모델\n");
        for (var e : sets.entrySet()) {
            List<Sample> samples = e.getValue() ? dialog(e.getKey()) : marked(e.getKey());
            Map<String, Score[]> by = new LinkedHashMap<>();
            for (Sample s : samples) {
                for (String k : List.of(s.section(), "전체")) {
                    Score[] sc = by.computeIfAbsent(k, x -> new Score[]{new Score(), new Score(), new Score()});
                    sc[0].add(s.gold(), rules.detect(s.text(), NAME, s.ctx()));
                    sc[1].add(s.gold(), modelOnly.detect(s.text(), NAME, s.ctx()));
                    sc[2].add(s.gold(), both.detect(s.text(), NAME, s.ctx()));
                }
            }
            out.append(e.getKey()).append(' ').append(samples.size()).append("문장\n");
            by.forEach((k, v) -> out.append("  ").append(k).append(": ").append(v[0]).append(" | ").append(v[1])
                    .append(" | ").append(v[2]).append('\n'));
        }
        System.out.println(out);
        Path report = Path.of("build", holdout ? "model-eval-holdout.txt" : "model-eval-dev.txt");
        Files.createDirectories(report.getParent());
        Files.writeString(report, out.toString(), StandardCharsets.UTF_8);
    }

    List<Sample> marked(String name) throws Exception {
        List<Sample> out = new ArrayList<>();
        List<String> lines = Files.readAllLines(evalDir.resolve(name), StandardCharsets.UTF_8);
        String section = "";
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i).strip();
            if (l.startsWith("## ")) {
                section = l.substring(3).strip();
                continue;
            }
            if (l.isEmpty() || l.startsWith("#")) {
                continue;
            }
            StringBuilder text = new StringBuilder();
            List<int[]> gold = new ArrayList<>();
            int k = 0;
            while (true) {
                int o = l.indexOf("[[", k);
                if (o < 0) {
                    text.append(l, k, l.length());
                    break;
                }
                int c = l.indexOf("]]", o);
                text.append(l, k, o);
                int s = text.length();
                text.append(l, o + 2, c);
                gold.add(new int[]{s, text.length()});
                k = c + 2;
            }
            out.add(new Sample(i + 1, section, text.toString(), gold, DetectionContext.NONE));
        }
        return out;
    }

    List<Sample> dialog(String name) throws Exception {
        List<Sample> out = new ArrayList<>();
        DialogTracker tracker = null;
        int last = -10;
        int call = 0;
        for (Sample m : marked(name)) {
            if (m.line() != last + 1) {
                tracker = new DialogTracker(100);
                call++;
            }
            last = m.line();
            boolean agent = m.text().startsWith("상담사:");
            int cut = m.text().indexOf(':') + 1;
            while (cut < m.text().length() && m.text().charAt(cut) == ' ') {
                cut++;
            }
            int shift = cut;
            String text = m.text().substring(cut);
            DetectionContext ctx = tracker.next("call-" + call, agent, text);
            if (!agent) {
                out.add(new Sample(m.line(), m.section(), text,
                        m.gold().stream().map(g -> new int[]{g[0] - shift, g[1] - shift}).toList(), ctx));
            }
        }
        return out;
    }
}
