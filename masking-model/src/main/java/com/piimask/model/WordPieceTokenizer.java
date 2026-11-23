package com.piimask.model;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * BERT WordPiece 토크나이저(HuggingFace BertNormalizer + BertPreTokenizer + WordPiece 와 같은 결과).
 * KoELECTRA 설정 기준: 소문자화·악센트 제거 없음, 한자 앞뒤 분리, 제어 문자 제거.
 * 네이티브 라이브러리 없이 순수 Java 로 동작한다(DJL tokenizers 는 실행 중 네이티브 다운로드를 시도할 수 있어 쓰지 않음).
 * 오프셋은 원문 기준 UTF-16 위치(String 인덱스). 스레드 안전.
 */
public final class WordPieceTokenizer {

    public static final String CLS = "[CLS]";
    public static final String SEP = "[SEP]";
    public static final String UNK = "[UNK]";
    private static final int MAX_CHARS_PER_WORD = 100;

    /** 토큰 하나: 어휘 id 와 원문 위치 [start, end) */
    public record Token(int id, int start, int end) {
    }

    private final Map<String, Integer> vocab;
    private final int clsId;
    private final int sepId;
    private final int unkId;

    public WordPieceTokenizer(Map<String, Integer> vocab) {
        this.vocab = Map.copyOf(vocab);
        this.clsId = require(CLS);
        this.sepId = require(SEP);
        this.unkId = require(UNK);
    }

    /** vocab.txt: 한 줄에 토큰 하나, 줄 번호(0부터)가 id */
    public static WordPieceTokenizer load(Path vocabFile) {
        try {
            List<String> lines = Files.readAllLines(vocabFile, StandardCharsets.UTF_8);
            Map<String, Integer> v = new HashMap<>(lines.size() * 2);
            for (int i = 0; i < lines.size(); i++) {
                v.putIfAbsent(lines.get(i), i);
            }
            return new WordPieceTokenizer(v);
        } catch (IOException e) {
            throw new UncheckedIOException("어휘 파일을 읽지 못했습니다", e);
        }
    }

    private int require(String t) {
        Integer id = vocab.get(t);
        if (id == null) {
            throw new IllegalArgumentException("어휘에 " + t + " 가 없습니다");
        }
        return id;
    }

    public int clsId() {
        return clsId;
    }

    public int sepId() {
        return sepId;
    }

    /** 특수 토큰([CLS]/[SEP]) 없이 본문 토큰만 */
    public List<Token> tokenize(String text) {
        List<Token> out = new ArrayList<>();
        for (int[] w : preTokenize(text)) {
            wordPiece(text, w[0], w[1], out);
        }
        return out;
    }

    /**
     * 정규화 + 사전 분리: 공백으로 나누고, 문장부호·한자는 한 글자씩 따로 낸다. 제어 문자는 버린다.
     * 결과는 원문 위치 [start, end) 의 단어 목록
     */
    List<int[]> preTokenize(String text) {
        List<int[]> words = new ArrayList<>();
        int start = -1;
        int i = 0;
        while (i < text.length()) {
            int cp = text.codePointAt(i);
            int n = Character.charCount(cp);
            boolean drop = cp == 0 || cp == 0xFFFD || isControl(cp);
            boolean space = !drop && isWhitespace(cp);
            boolean single = !drop && !space && (isPunctuation(cp) || isCjk(cp));
            if (drop || space || single) {
                if (start >= 0) {
                    words.add(new int[]{start, i});
                    start = -1;
                }
                if (single) {
                    words.add(new int[]{i, i + n});
                }
            } else if (start < 0) {
                start = i;
            }
            i += n;
        }
        if (start >= 0) {
            words.add(new int[]{start, text.length()});
        }
        return words;
    }

    private void wordPiece(String text, int from, int to, List<Token> out) {
        if (text.codePointCount(from, to) > MAX_CHARS_PER_WORD) {
            out.add(new Token(unkId, from, to));
            return;
        }
        List<Token> pieces = new ArrayList<>();
        int s = from;
        while (s < to) {
            int e = to;
            Integer found = null;
            while (s < e) {
                String sub = (s > from ? "##" : "") + text.substring(s, e);
                found = vocab.get(sub);
                if (found != null) {
                    break;
                }
                e = text.offsetByCodePoints(e, -1);
            }
            if (found == null) {
                out.add(new Token(unkId, from, to));
                return;
            }
            pieces.add(new Token(found, s, e));
            s = e;
        }
        out.addAll(pieces);
    }

    // HuggingFace tokenizers(normalizers/bert.rs, pre_tokenizers/bert.rs) 의 문자 분류를 따른다.
    // 한자 범위는 HF 구현 그대로(U+2B820~2B91F 는 한자로 보지 않고 U+2B920~2CEAF 는 본다. 설치된 tokenizers 로 확인함)

    static boolean isWhitespace(int cp) {
        if (cp == ' ' || cp == '\t' || cp == '\n' || cp == '\r') {
            return true;
        }
        return Character.getType(cp) == Character.SPACE_SEPARATOR || Character.isWhitespace(cp);
    }

    static boolean isControl(int cp) {
        if (cp == '\t' || cp == '\n' || cp == '\r') {
            return false;
        }
        int t = Character.getType(cp);
        return t == Character.CONTROL || t == Character.FORMAT || t == Character.PRIVATE_USE
                || t == Character.SURROGATE || t == Character.UNASSIGNED;
    }

    static boolean isPunctuation(int cp) {
        if ((cp >= 33 && cp <= 47) || (cp >= 58 && cp <= 64) || (cp >= 91 && cp <= 96) || (cp >= 123 && cp <= 126)) {
            return true;
        }
        int t = Character.getType(cp);
        return t == Character.CONNECTOR_PUNCTUATION || t == Character.DASH_PUNCTUATION || t == Character.START_PUNCTUATION
                || t == Character.END_PUNCTUATION || t == Character.INITIAL_QUOTE_PUNCTUATION
                || t == Character.FINAL_QUOTE_PUNCTUATION || t == Character.OTHER_PUNCTUATION;
    }

    static boolean isCjk(int cp) {
        return (cp >= 0x4E00 && cp <= 0x9FFF) || (cp >= 0x3400 && cp <= 0x4DBF) || (cp >= 0x20000 && cp <= 0x2A6DF)
                || (cp >= 0x2A700 && cp <= 0x2B73F) || (cp >= 0x2B740 && cp <= 0x2B81F) || (cp >= 0x2B920 && cp <= 0x2CEAF)
                || (cp >= 0xF900 && cp <= 0xFAFF) || (cp >= 0x2F800 && cp <= 0x2FA1F);
    }
}
