package app.quiz.question;

import app.quiz.auth.Actor;
import app.quiz.auth.Role;
import app.quiz.auth.UserAccounts;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "QUIZ_QUESTION_DB_ENABLED=true")
@AutoConfigureMockMvc
class QuestionManagementHttpTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @MockitoBean QuestionRepository repository;
    @MockitoBean UserAccounts accounts;

    @Test
    void onlySignedInActorCanReadPublicChaptersAndLearnerCannotReadAdminDetails() throws Exception {
        mvc.perform(get("/api/v1/chapters")).andExpect(status().isUnauthorized());
        verifyNoInteractions(repository);
        var learner = session(11, Role.LEARNER);
        when(repository.chapters()).thenReturn(List.of(new QuestionRepository.ChapterView("1", "DS01", "Data structures")));
        mvc.perform(get("/api/v1/chapters").session(learner))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].chapterId").value("1"))
                .andExpect(jsonPath("$.data[0].length()").value(3))
                .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get("/api/v1/admin/questions/999").session(learner))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        verify(repository).chapters();
        verifyNoMoreInteractions(repository);
    }

    @Test
    void adminListRejectsBlankRepeatedAndUnknownFilters() throws Exception {
        var admin = session(15, Role.ADMIN);
        String path = "/api/v1/admin/questions";
        mvc.perform(get(path).session(admin).param("page", ""))
                .andExpect(status().isBadRequest());
        mvc.perform(get(path).session(admin).param("pageSize", "1", "2"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(path).session(admin).param("userId", "1"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(repository);
    }

    @Test
    void adminDisableRequiresRealCsrfAndUsesExactRevision() throws Exception {
        var admin = session(15, Role.ADMIN);
        String path = "/api/v1/admin/questions/9/disable";
        mvc.perform(post(path).session(admin).contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":1}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("CSRF_INVALID"));
        verifyNoInteractions(repository);

        var csrfResponse = mvc.perform(get("/api/v1/auth/csrf").session(admin))
                .andExpect(status().isOk()).andReturn().getResponse();
        var token = json.readTree(csrfResponse.getContentAsByteArray()).path("data");
        when(repository.disable(9L, 2)).thenReturn(new QuestionRepository.DisableView("9", 3, "DISABLED"));
        mvc.perform(post(path).session(admin).header(token.path("headerName").asText(), token.path("token").asText())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":2}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.revision").value(3))
                .andExpect(jsonPath("$.data.status").value("DISABLED"));
        verify(repository).disable(9L, 2);
    }

    private MockHttpSession session(long id, Role role) {
        var actor = new Actor(id, "test_user_" + id, role, true);
        when(accounts.findActorById(id)).thenReturn(Optional.of(actor));
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(actor, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role.name()))));
        var session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
        Instant now = Instant.now();
        session.setAttribute("app.quiz.auth.SessionGuard.loggedInAt", now);
        session.setAttribute("app.quiz.auth.SessionGuard.lastActiveAt", now);
        return session;
    }
}
