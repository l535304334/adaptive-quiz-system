package app.quiz.records;

import app.quiz.auth.Actor;
import app.quiz.auth.Role;
import app.quiz.practice.PracticeDeadlineFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class LearningRecordsControllerTest {
    private static final Actor ACTOR = new Actor(9, "learner", Role.LEARNER, true);
    private final LearningQueries queries = mock(LearningQueries.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.standaloneSetup(new LearningRecordsController(queries))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .addFilters((request, response, chain) -> {
                    var context = SecurityContextHolder.createEmptyContext();
                    context.setAuthentication(new UsernamePasswordAuthenticationToken(ACTOR, null, List.of()));
                    SecurityContextHolder.setContext(context);
                    try {
                        chain.doFilter(request, response);
                    } finally {
                        SecurityContextHolder.clearContext();
                    }
                }).addFilters(new PracticeDeadlineFilter()).build();
    }

    @Test
    void historyUsesAuthenticatedIdentityAndPaginationDefaults() throws Exception {
        when(queries.history(eq(ACTOR), eq(30L), eq(1), eq(20), anyLong()))
                .thenReturn(new LearningQueries.Page<>(List.of(), 1, 20, 0));
        mvc.perform(get("/api/v1/learning/history").param("sessionId", "30"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.items").isEmpty())
                .andExpect(jsonPath("$.data.pageSize").value(20))
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.requestId").isString());
        verify(queries).history(eq(ACTOR), eq(30L), eq(1), eq(20), anyLong());
    }

    @Test
    void rejectsOwnerOverrideDuplicatesAndInvalidPaginationBeforeReading() throws Exception {
        mvc.perform(get("/api/v1/learning/history").param("userId", "99"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
        mvc.perform(get("/api/v1/learning/history").param("page", "1", "2"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/learning/history").param("sessionId", "1.0"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/learning/mistakes").param("pageSize", "101"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/learning/chapter-stats").param("chapterId", "1"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(queries);
    }

    @Test
    void serializesZeroDenominatorAsNullAndUsesExplicitStatisticsFields() throws Exception {
        when(queries.chapterStats(eq(ACTOR), anyLong())).thenReturn(List.of(
                new LearningQueries.ChapterStats("1", 0, 0, 2, 1, 1, null),
                new LearningQueries.ChapterStats("2", 2, 1, 2, 2, 0, 0.5)));
        mvc.perform(get("/api/v1/learning/chapter-stats")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].chapterId").value("1"))
                .andExpect(jsonPath("$.data[0].rawAccuracy").hasJsonPath())
                .andExpect(jsonPath("$.data[0].rawAccuracy").isEmpty())
                .andExpect(jsonPath("$.data[1].rawAccuracy").value(0.5))
                .andExpect(jsonPath("$.data[0].userId").doesNotHaveJsonPath());
    }

    @Test
    void activeMistakesReturnsRequestedPage() throws Exception {
        when(queries.mistakes(eq(ACTOR), eq(2), eq(3), anyLong()))
                .thenReturn(new LearningQueries.Page<>(List.of(), 2, 3, 3));
        mvc.perform(get("/api/v1/learning/mistakes").param("page", "2").param("pageSize", "3"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.page").value(2))
                .andExpect(jsonPath("$.data.pageSize").value(3))
                .andExpect(jsonPath("$.data.total").value(3));
    }
}
