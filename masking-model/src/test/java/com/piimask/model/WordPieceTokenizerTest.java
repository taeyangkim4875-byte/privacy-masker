package com.piimask.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HuggingFace ElectraTokenizerFast(KoELECTRA v3) 출력과 같은지: train_ner.py 가 만든 골든 파일(가짜 문장)과 비교.
 * 골든 오프셋은 파이썬 문자(코드포인트) 기준이라 UTF-16 위치로 바꿔 비교한다.
 */
class WordPieceTokenizerTest {

    static Path resource(String name) throws URISyntaxException {
        return Path.of(WordPieceTokenizerTest.class.getResource("/model/" + name).toURI());
    }

    @Test
    void matches_huggingface_golden() throws Exception {
        WordPieceTokenizer tok = WordPieceTokenizer.load(resource("vocab.txt"));
        ObjectMapper om = new ObjectMapper();
        List<String> lines = Files.readAllLines(resource("tokenizer-golden.jsonl"), StandardCharsets.UTF_8);
        assertTrue(lines.size() >= 300);
        int n = 0;
        for (String line : lines) {
            JsonNode j = om.readTree(line);
            String text = j.get("text").asText();
            List<Integer> ids = new ArrayList<>();
            List<String> offs = new ArrayList<>();
            ids.add(tok.clsId());
            offs.add("0-0");
            for (WordPieceTokenizer.Token t : tok.tokenize(text)) {
                ids.add(t.id());
                offs.add(t.start() + "-" + t.end());
            }
            ids.add(tok.sepId());
            offs.add("0-0");
            List<Integer> wantIds = new ArrayList<>();
            j.get("ids").forEach(x -> wantIds.add(x.asInt()));
            List<String> wantOffs = new ArrayList<>();
            j.get("offsets").forEach(x -> {
                int s = x.get(0).asInt();
                int e = x.get(1).asInt();
                wantOffs.add(s == e ? s + "-" + e : text.offsetByCodePoints(0, s) + "-" + text.offsetByCodePoints(0, e));
            });
            // 실패해도 원문 대신 줄 번호만 보인다
            assertEquals(wantIds, ids, "토큰 id 다름: 골든 " + (n + 1) + "번째 줄");
            assertEquals(wantOffs, offs, "오프셋 다름: 골든 " + (n + 1) + "번째 줄");
            n++;
        }
    }

    @Test
    void unknown_and_long_words() {
        WordPieceTokenizer tok = new WordPieceTokenizer(Map.of("[CLS]", 0, "[SEP]", 1, "[UNK]", 2, "가", 3, "##나", 4, "!", 5));
        List<WordPieceTokenizer.Token> t = tok.tokenize("가나! 다 " + "가".repeat(101));
        assertEquals(List.of(3, 4, 5, 2, 2), t.stream().map(WordPieceTokenizer.Token::id).toList());
        assertEquals(0, t.get(0).start());
        assertEquals(2, t.get(1).end());
        assertEquals(List.of(), tok.tokenize(" \t\n "));
        assertEquals(List.of(), tok.tokenize("\u0000​"));
    }

    @Test
    void vocab_without_special_tokens_is_rejected() {
        assertThrows(IllegalArgumentException.class, () -> new WordPieceTokenizer(Map.of("가", 0)));
    }

    @Test
    void punctuation_and_cjk_are_split() {
        WordPieceTokenizer tok = new WordPieceTokenizer(Map.of("[CLS]", 0, "[SEP]", 1, "[UNK]", 2));
        assertEquals(6, tok.preTokenize("漢字-a,b").size());
        assertTrue(WordPieceTokenizer.isWhitespace(' '));
        assertTrue(WordPieceTokenizer.isPunctuation('·'));
    }

    static String read(Path p) throws IOException {
        return Files.readString(p, StandardCharsets.UTF_8);
    }
}
