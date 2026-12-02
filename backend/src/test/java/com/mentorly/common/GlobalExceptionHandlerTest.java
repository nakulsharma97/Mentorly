package com.mentorly.common;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Standard Spring MVC request errors are client errors. The generic catch-all
 * used to turn every one of them into a 500 (and a Sentry event); these tests
 * pin the correct status and the error envelope.
 */
class GlobalExceptionHandlerTest {

    private MockMvc mockMvc;

    @RestController
    static class ProbeController {

        @PostMapping(value = "/probe/body", consumes = MediaType.APPLICATION_JSON_VALUE)
        void body(@RequestBody Map<String, Object> body) {
        }

        @GetMapping("/probe/header")
        void header(@RequestHeader("X-Required") String value) {
        }

        @GetMapping("/probe/param")
        void param(@RequestParam("q") String q) {
        }

        @GetMapping("/probe/get-only")
        void getOnly() {
        }

        @GetMapping(value = "/probe/accepts", produces = MediaType.APPLICATION_JSON_VALUE)
        Map<String, String> accepts() {
            return Map.of("ok", "true");
        }

        @PostMapping("/probe/too-large")
        void tooLarge() {
            throw new MaxUploadSizeExceededException(1024L);
        }
    }

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void malformedJsonIsBadRequest() throws Exception {
        mockMvc.perform(post("/probe/body")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"not json\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.retryable").value(false));
    }

    @Test
    void missingHeaderIsBadRequest() throws Exception {
        mockMvc.perform(get("/probe/header"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.code").value("BAD_REQUEST"));
    }

    @Test
    void missingRequestParameterIsBadRequest() throws Exception {
        mockMvc.perform(get("/probe/param"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.code").value("BAD_REQUEST"));
    }

    @Test
    void unsupportedMethodIsMethodNotAllowed() throws Exception {
        mockMvc.perform(post("/probe/get-only"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.data.code").value("METHOD_NOT_ALLOWED"));
    }

    @Test
    void unsupportedMediaTypeIsUnsupportedMediaType() throws Exception {
        mockMvc.perform(post("/probe/body")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.data.code").value("UNSUPPORTED_MEDIA_TYPE"));
    }

    @Test
    void unacceptableMediaTypeIsNotAcceptable() throws Exception {
        // The client rejects every media type the app can write, so the correct
        // answer is 406 — status is what matters, the body cannot be JSON here.
        mockMvc.perform(get("/probe/accepts").accept(MediaType.APPLICATION_XML))
                .andExpect(status().isNotAcceptable());
    }

    @Test
    void oversizedUploadIsPayloadTooLarge() throws Exception {
        mockMvc.perform(post("/probe/too-large"))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.data.code").value("PAYLOAD_TOO_LARGE"));
    }
}
