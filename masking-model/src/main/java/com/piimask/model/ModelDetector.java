package com.piimask.model;

import com.piimask.core.EntityType;
import com.piimask.core.Span;
import com.piimask.core.detect.Detector;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

/**
 * 이름 인식 모델 탐지기("이름(모델)"). 다른 탐지기와 같은 스팬을 낸다. 모델 수명은 호출자가 관리한다(닫지 않음).
 * 문맥(DetectionContext)은 쓰지 않는다. filter 로 이름 사전의 예외어를 모델 스팬에도 적용한다
 * (반복되는 모델 오탐은 예외 사전으로 막는다).
 */
public final class ModelDetector implements Detector {

    public static final String NAME = "이름(모델)";

    private final NameModel model;
    private final double threshold;
    private final BiFunction<String, List<Span>, List<Span>> filter;

    public ModelDetector(NameModel model, double threshold) {
        this(model, threshold, (t, s) -> s);
    }

    /** filter: (원문, 모델 스팬) → 남길 스팬. 예: NameRuleDetector::applyExceptions */
    public ModelDetector(NameModel model, double threshold, BiFunction<String, List<Span>, List<Span>> filter) {
        if (!(threshold > 0 && threshold < 1)) {
            throw new IllegalArgumentException("임계값은 0과 1 사이여야 합니다");
        }
        this.model = model;
        this.threshold = threshold;
        this.filter = filter;
    }

    public double threshold() {
        return threshold;
    }

    public NameModel.Info info() {
        return model.info();
    }

    @Override
    public EntityType type() {
        return EntityType.NAME;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<Span> detect(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<Span> out = new ArrayList<>();
        for (int[] s : model.predict(text, threshold)) {
            out.add(new Span(s[0], s[1], EntityType.NAME, NAME));
        }
        return filter.apply(text, out);
    }
}
