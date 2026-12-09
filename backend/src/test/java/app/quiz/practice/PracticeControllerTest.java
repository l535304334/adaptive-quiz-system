package app.quiz.practice;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class PracticeControllerTest {
    private static final String BASE = "/api/v1/practice/sessions";
    private final PracticeService service = mock(PracticeService.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.standaloneSetup(new PracticeController(service))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .addFilters(new PracticeDeadlineFilter()).build();
    }

    @Test
    void mediaAndKeyFailuresUseContractEnvelopeWithoutCallingService() throws Exception {
        mvc.perform(post(BASE + "/2/end").contentType(MediaType.TEXT_PLAIN).content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
        mvc.perform(post(BASE + "/2/end").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_KEY_REQUIRED"));
        mvc.perform(post(BASE + "/2/end").contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "one", "two").content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
        verifyNoInteractions(service);
    }

    @Test
    void unknownCommitUses503AndRecoveryUsesResponseEnvelope() throws Exception {
        when(service.execute(isNull(), any(), anyLong())).thenThrow(PracticeFailure.unknown());
        mvc.perform(post(BASE + "/2/end").contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "existing_key").content("{}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("COMMAND_OUTCOME_UNKNOWN"))
                .andExpect(jsonPath("$.requestId").isString());
        mvc.perform(get(BASE + "/active")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data").hasJsonPath())
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(jsonPath("$.requestId").isString());
        verify(service).recover(isNull(), isNull(), anyLong());
    }
}
