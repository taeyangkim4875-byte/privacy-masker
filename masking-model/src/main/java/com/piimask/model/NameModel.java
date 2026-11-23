package com.piimask.model;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * 이름 인식 모델(ONNX, BIO 토큰 분류) 추론. 모델 폴더: model.onnx, vocab.txt, model.properties(train/train_ner.py 가 만든다).
 * <ul>
 *   <li>불러올 때 model.onnx·vocab.txt 의 SHA-256 을 model.properties 값과 비교한다(다르면 거부). 같은 폴더의 값이므로
 *       파일 손상·덜 복사된 파일을 막는 용도이고, 폴더에 쓸 수 있는 사람의 교체까지 막지는 못한다(교체는 메타 DB 기록·감사로 드러난다)</li>
 *   <li>최대 길이를 넘는 문장은 토큰 창을 반씩 겹쳐 밀며 추론하고, 토큰마다 그 토큰이 창 가운데에 가장 가까운 창의 값을 쓴다
 *       (창 끝 토큰은 문맥이 잘려 덜 믿을 만하다)</li>
 *   <li>스팬 복원 규칙은 train/ner_common.decode 와 같다</li>
 * </ul>
 * 원문은 로그·예외 메시지에 넣지 않는다. 스레드 안전(OrtSession 은 동시 run 을 지원). 다 쓰면 close.
 */
public final class NameModel implements AutoCloseable {

    /** 모델 정보(화면·메타 DB 기록용, 원문 없음) */
    public record Info(String name, String version, String sha256, int maxLength, double threshold, String base) {
    }

    private static final String[] INPUTS = {"input_ids", "attention_mask", "token_type_ids"};

    private final OrtEnvironment env;
    private final OrtSession session;
    private final WordPieceTokenizer tokenizer;
    private final Info info;
    private final int labelB;
    private final int labelI;

    private NameModel(OrtEnvironment env, OrtSession session, WordPieceTokenizer tokenizer, Info info, int labelB, int labelI) {
        this.env = env;
        this.session = session;
        this.tokenizer = tokenizer;
        this.info = info;
        this.labelB = labelB;
        this.labelI = labelI;
    }

    /** intraOpThreads: 추론 하나에 쓸 CPU 스레드 수(0 이면 ONNX Runtime 기본) */
    public static NameModel load(Path dir, int intraOpThreads) {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(dir.resolve("model.properties"))) {
            p.load(in);
        } catch (IOException e) {
            throw new UncheckedIOException("model.properties 를 읽지 못했습니다", e);
        }
        Path onnx = dir.resolve("model.onnx");
        String expected = p.getProperty("sha256", "");
        String actual = sha256(onnx);
        if (!actual.equalsIgnoreCase(expected)) {
            throw new IllegalStateException("model.onnx 의 SHA-256 이 model.properties 와 다릅니다");
        }
        List<String> labels = Arrays.asList(p.getProperty("labels", "").split(","));
        int b = labels.indexOf("B-PER");
        int i = labels.indexOf("I-PER");
        if (labels.indexOf("O") < 0 || b < 0 || i < 0) {
            throw new IllegalStateException("model.properties 의 labels 에 O, B-PER, I-PER 가 있어야 합니다");
        }
        String vocabSha = p.getProperty("vocabSha256");
        if (vocabSha != null && !sha256(dir.resolve("vocab.txt")).equalsIgnoreCase(vocabSha)) {
            throw new IllegalStateException("vocab.txt 의 SHA-256 이 model.properties 와 다릅니다");
        }
        Info info = new Info(p.getProperty("name", "?"), p.getProperty("version", "?"), actual,
                Integer.parseInt(p.getProperty("maxLength", "128")), Double.parseDouble(p.getProperty("threshold", "0.5")),
                p.getProperty("base", "?"));
        if (info.maxLength() < 8) {
            throw new IllegalStateException("maxLength 가 너무 작습니다");
        }
        if (!(info.threshold() > 0 && info.threshold() < 1)) {
            throw new IllegalStateException("model.properties 의 threshold 는 0과 1 사이여야 합니다");
        }
        WordPieceTokenizer tok = WordPieceTokenizer.load(dir.resolve("vocab.txt"));
        try {
            OrtEnvironment env = OrtEnvironment.getEnvironment();
            try (OrtSession.SessionOptions so = new OrtSession.SessionOptions()) {
                if (intraOpThreads > 0) {
                    so.setIntraOpNumThreads(intraOpThreads);
                }
                so.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
                OrtSession session = env.createSession(onnx.toString(), so);
                return new NameModel(env, session, tok, info, b, i);
            }
        } catch (OrtException e) {
            throw new IllegalStateException("ONNX 모델을 불러오지 못했습니다: " + e.getCode(), e);
        }
    }

    public Info info() {
        return info;
    }

    WordPieceTokenizer tokenizer() {
        return tokenizer;
    }

    /** 이름 스팬 [start, end) 목록(원문 UTF-16 위치). threshold: 이름일 확률(B+I) 기준 */
    public List<int[]> predict(String text, double threshold) {
        return predictAll(List.of(text), threshold).get(0);
    }

    /** 여러 문장을 한 번에(같은 길이 창끼리 묶어 배치 추론) */
    public List<List<int[]>> predictAll(List<String> texts, double threshold) {
        List<List<WordPieceTokenizer.Token>> toks = new ArrayList<>(texts.size());
        List<int[]> windows = new ArrayList<>(); // {문장 번호, 시작 토큰, 끝 토큰}
        int body = info.maxLength() - 2;
        for (int t = 0; t < texts.size(); t++) {
            List<WordPieceTokenizer.Token> tk = tokenizer.tokenize(texts.get(t));
            toks.add(tk);
            if (tk.size() <= body) {
                if (!tk.isEmpty()) {
                    windows.add(new int[]{t, 0, tk.size()});
                }
                continue;
            }
            int stride = body / 2;
            for (int s = 0; ; s += stride) {
                int e = Math.min(tk.size(), s + body);
                windows.add(new int[]{t, s, e});
                if (e == tk.size()) {
                    break;
                }
            }
        }
        // 토큰별 [P(O), P(B), P(I)]. 창이 겹치면 그 토큰이 창 가운데에 더 가까운(양쪽 문맥이 더 긴) 창의 값
        float[][][] probs = new float[texts.size()][][];
        int[][] margin = new int[texts.size()][];
        for (int t = 0; t < texts.size(); t++) {
            probs[t] = new float[toks.get(t).size()][];
            margin[t] = new int[toks.get(t).size()];
            java.util.Arrays.fill(margin[t], -1);
        }
        windows.sort((x, y) -> Integer.compare(x[2] - x[1], y[2] - y[1]));
        int batch = 16;
        for (int k = 0; k < windows.size(); k += batch) {
            List<int[]> chunk = windows.subList(k, Math.min(windows.size(), k + batch));
            float[][][] out = run(chunk, toks);
            for (int j = 0; j < chunk.size(); j++) {
                int[] w = chunk.get(j);
                int total = toks.get(w[0]).size();
                for (int x = w[1]; x < w[2]; x++) {
                    // 문장 처음·끝에 닿은 창 끝은 잘린 문맥이 아니다
                    int left = w[1] == 0 ? Integer.MAX_VALUE / 2 : x - w[1];
                    int right = w[2] == total ? Integer.MAX_VALUE / 2 : w[2] - 1 - x;
                    int m = Math.min(left, right);
                    if (m > margin[w[0]][x]) {
                        margin[w[0]][x] = m;
                        probs[w[0]][x] = out[j][x - w[1] + 1];
                    }
                }
            }
        }
        List<List<int[]>> result = new ArrayList<>(texts.size());
        for (int t = 0; t < texts.size(); t++) {
            result.add(decode(texts.get(t), toks.get(t), probs[t], threshold));
        }
        return result;
    }

    private float[][][] run(List<int[]> chunk, List<List<WordPieceTokenizer.Token>> toks) {
        int n = chunk.size();
        int len = 0;
        for (int[] w : chunk) {
            len = Math.max(len, w[2] - w[1] + 2);
        }
        long[][] ids = new long[n][len];
        long[][] mask = new long[n][len];
        long[][] types = new long[n][len];
        for (int j = 0; j < n; j++) {
            int[] w = chunk.get(j);
            List<WordPieceTokenizer.Token> tk = toks.get(w[0]);
            ids[j][0] = tokenizer.clsId();
            mask[j][0] = 1;
            int c = 1;
            for (int x = w[1]; x < w[2]; x++) {
                ids[j][c] = tk.get(x).id();
                mask[j][c] = 1;
                c++;
            }
            ids[j][c] = tokenizer.sepId();
            mask[j][c] = 1;
        }
        try (OnnxTensor a = OnnxTensor.createTensor(env, ids);
             OnnxTensor b = OnnxTensor.createTensor(env, mask);
             OnnxTensor c = OnnxTensor.createTensor(env, types);
             OrtSession.Result r = session.run(Map.of(INPUTS[0], a, INPUTS[1], b, INPUTS[2], c))) {
            float[][][] logits = (float[][][]) r.get(0).getValue();
            for (float[][] seq : logits) {
                for (float[] row : seq) {
                    softmax(row);
                }
            }
            return logits;
        } catch (OrtException e) {
            throw new IllegalStateException("모델 추론 실패: " + e.getCode(), e);
        }
    }

    private static void softmax(float[] v) {
        float max = Float.NEGATIVE_INFINITY;
        for (float x : v) {
            max = Math.max(max, x);
        }
        double sum = 0;
        for (int i = 0; i < v.length; i++) {
            v[i] = (float) Math.exp(v[i] - max);
            sum += v[i];
        }
        for (int i = 0; i < v.length; i++) {
            v[i] /= (float) sum;
        }
    }

    /** train/ner_common.decode 와 같은 규칙: 이름 확률 ≥ threshold 인 토큰을 잇고, B 가 I 보다 높으면 새 스팬. 앞뒤 공백 제거 */
    List<int[]> decode(String text, List<WordPieceTokenizer.Token> tk, float[][] probs, double threshold) {
        List<int[]> spans = new ArrayList<>();
        int[] cur = null;
        for (int x = 0; x < tk.size(); x++) {
            float[] p = probs[x];
            boolean name = p != null && p[labelB] + p[labelI] >= threshold;
            if (name && cur != null && p[labelB] <= p[labelI]) {
                cur[1] = tk.get(x).end();
            } else if (name) {
                if (cur != null) {
                    spans.add(cur);
                }
                cur = new int[]{tk.get(x).start(), tk.get(x).end()};
            } else {
                if (cur != null) {
                    spans.add(cur);
                }
                cur = null;
            }
        }
        if (cur != null) {
            spans.add(cur);
        }
        List<int[]> out = new ArrayList<>(spans.size());
        for (int[] s : spans) {
            int a = s[0];
            int b = s[1];
            while (a < b && Character.isWhitespace(text.charAt(a))) {
                a++;
            }
            while (b > a && Character.isWhitespace(text.charAt(b - 1))) {
                b--;
            }
            if (b > a) {
                out.add(new int[]{a, b});
            }
        }
        return out;
    }

    static String sha256(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) {
                md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (IOException e) {
            throw new UncheckedIOException("모델 파일을 읽지 못했습니다", e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        try {
            session.close();
        } catch (OrtException e) {
            throw new IllegalStateException("모델 세션을 닫지 못했습니다: " + e.getCode(), e);
        }
    }
}
