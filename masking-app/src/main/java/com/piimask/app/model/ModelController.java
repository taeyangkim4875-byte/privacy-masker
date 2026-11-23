package com.piimask.app.model;

import com.piimask.app.dict.EngineProvider;
import com.piimask.app.model.ModelService.Status;
import com.piimask.app.support.ApiException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 이름 인식 모델 상태(설정자·감사자)와 켜기·임계값·다시 불러오기(설정자). 원문은 다루지 않는다 */
@RestController
@RequestMapping("/api/model")
public class ModelController {

    public record UpdateRequest(Boolean enabled, Double threshold) {
    }

    private final ModelService models;
    private final EngineProvider engines;

    public ModelController(ModelService models, EngineProvider engines) {
        this.models = models;
        this.engines = engines;
    }

    @GetMapping
    public Status status() {
        return models.status();
    }

    @PutMapping
    public Status update(@RequestBody UpdateRequest r) {
        if (r == null || r.enabled() == null) {
            throw ApiException.badRequest("enabled 를 지정하세요");
        }
        models.update(r.enabled(), r.threshold());
        engines.reload();
        return models.status();
    }

    @PostMapping("/reload")
    public Status reload() {
        try {
            return models.reload();
        } finally {
            // 실패해도(모델 없음) 엔진은 다시 만들어 이전 모델을 쓰지 않게 한다
            engines.reload();
        }
    }
}
