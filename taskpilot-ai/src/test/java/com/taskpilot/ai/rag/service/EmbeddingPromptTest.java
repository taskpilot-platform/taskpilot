package com.taskpilot.ai.rag.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class EmbeddingPromptTest {

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(nullValues = "null", value = {
            "04-bien-ban-hop.docx, 04-bien-ban-hop",
            "Đặc tả v1.2.pdf,      Đặc tả v1.2",
            "README,               README",
            ".md,                  none",
            "null,                 none"
    })
    @DisplayName("A chunk is embedded with the file name, without its extension, as the title")
    void documentPrompt(String filename, String title) {
        assertThat(EmbeddingPrompt.forDocument(filename, "Nhóm đồng ý tăng lên 7 cuốn."))
                .isEqualTo("title: " + title + " | text: Nhóm đồng ý tăng lên 7 cuốn.");
    }

    @Test
    @DisplayName("A question is embedded as a question answering query")
    void queryPrompt() {
        assertThat(EmbeddingPrompt.forQuery("thẻ phổ thông được mượn mấy cuốn?"))
                .isEqualTo("task: question answering | query: thẻ phổ thông được mượn mấy cuốn?");
    }
}
