// 이름 인식 모델(ONNX) 추론 탐지기. 모델 파일은 저장소에 없고 실행 시 폴더로 받는다(train/train_ner.py 산출물)
plugins {
    `java-library`
}

dependencies {
    api(project(":masking-core"))
    // CPU 추론. Windows·Linux·macOS 네이티브 라이브러리가 jar 에 들어 있어 실행 중 다운로드가 없다
    implementation("com.microsoft.onnxruntime:onnxruntime:1.31.0")

    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("com.fasterxml.jackson.core:jackson-databind:2.19.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// 모델 폴더(기본 train/out/model). 없으면 모델이 필요한 테스트는 건너뛴다
tasks.withType<Test>().configureEach {
    systemProperty("piimask.model.dir",
        (findProperty("modelDir") as String?) ?: rootProject.layout.projectDirectory.dir("train/out/model").asFile.path)
    systemProperty("piimask.eval.dir", rootProject.layout.projectDirectory.dir("masking-core/src/test/resources/eval").asFile.path)
    // 보류셋 측정(학습 설정을 정한 뒤 한 번만): ./gradlew :masking-model:test --tests "*ModelEvalTest*" -Pholdout=true
    systemProperty("piimask.eval.holdout", (findProperty("holdout") as String?) ?: "false")
    (findProperty("evalThreshold") as String?)?.let { systemProperty("piimask.eval.threshold", it) }
    maxHeapSize = "1g"
}
