package com.taskpilot.infrastructure.exception;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A mistake made by the caller must answer 4xx with a JSON body, never an internal error (DEF-004, DEF-007, DEF-010). */
class InvalidRequestStatusTest {

    enum Status { TODO, DONE }

    record Move(Status status) {
    }

    @RestController
    static class SampleController {
        @PostMapping("/upload")
        void upload(@RequestParam("file") MultipartFile file) {
        }

        @PostMapping("/move")
        void move(@RequestBody Move move) {
        }

        @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        SseEmitter stream() {
            throw new BusinessException(404, "error.ai.session_not_found", "Chat session not found");
        }

        @PostMapping(value = "/broken", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        SseEmitter broken() {
            throw new IllegalStateException("private detail");
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new SampleController())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @Test
    void missingFilePartReturns400() throws Exception {
        mvc.perform(multipart("/upload").param("description", "no file attached"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value(containsString("file")));
    }

    @Test
    void unknownEnumValueAndBrokenJsonReturn400WithoutLeakingInternals() throws Exception {
        for (String body : new String[] {"{\"status\":\"NON_EXISTENT\"}", "{\"status\":"}) {
            mvc.perform(post("/move").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().string(not(containsString("TODO"))))
                    .andExpect(content().string(not(containsString("taskpilot"))));
        }
    }

    @Test
    void wrongMethodAndWrongMediaTypeKeepTheirOwnStatus() throws Exception {
        mvc.perform(get("/move")).andExpect(status().isMethodNotAllowed());
        mvc.perform(post("/move").contentType(MediaType.TEXT_PLAIN).content("x"))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void sseClientStillReceivesTheRealStatusAsJson() throws Exception {
        mvc.perform(post("/stream").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.message").value("Chat session not found"));
    }

    @Test
    void realServerFailureStaysA500WithoutItsPrivateMessage() throws Exception {
        mvc.perform(post("/broken").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isInternalServerError())
                .andExpect(content().string(not(containsString("private detail"))));
    }
}
