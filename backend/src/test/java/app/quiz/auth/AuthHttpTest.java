package app.quiz.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class AuthHttpTest {
    private static final String API = "/api/v1";
    private static final String ACCOUNT = "test_learner";
    private static final String SAMPLE_PASSWORD = " sample phrase ";
    private static final Instant START = Instant.parse("2026-11-14T08:00:00Z");
    private static final BCryptPasswordEncoder BCRYPT = new BCryptPasswordEncoder();
    private static final String SAMPLE_HASH = BCRYPT.encode(SAMPLE_PASSWORD);

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    @MockitoBean
    private UserAccounts accounts;

    @MockitoBean
    private Clock clock;

    private Instant now;

    @BeforeEach
    void setClock() {
        now = START;
        when(clock.instant()).thenAnswer(call -> now);
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
    }

    @Test
    void registersOnlyAnEnabledLearnerAndStoresCostTwelveHashWithoutLoggingIn() throws Exception {
        Csrf csrf = csrf(null);
        when(accounts.insert(eq(ACCOUNT), anyString(), eq(Role.LEARNER)))
                .thenReturn(new Actor(17, ACCOUNT, Role.LEARNER, true));

        mvc.perform(withCsrf("/auth/register", credentials(ACCOUNT, SAMPLE_PASSWORD), csrf))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.requestId").isNotEmpty())
                .andExpect(jsonPath("$.data.userId").value("17"))
                .andExpect(jsonPath("$.data.accountCode").value(ACCOUNT))
                .andExpect(jsonPath("$.data.role").value("LEARNER"))
                .andExpect(jsonPath("$.data.length()").value(3));

        ArgumentCaptor<String> persistedHash = ArgumentCaptor.forClass(String.class);
        verify(accounts).insert(eq(ACCOUNT), persistedHash.capture(), eq(Role.LEARNER));
        assertThat(persistedHash.getValue()).startsWith("$2a$12$").isNotEqualTo(SAMPLE_PASSWORD);
        assertThat(BCRYPT.matches(SAMPLE_PASSWORD, persistedHash.getValue())).isTrue();
        assertThat(BCRYPT.matches(SAMPLE_PASSWORD.trim(), persistedHash.getValue())).isFalse();

        mvc.perform(get(API + "/users/me").session(csrf.session()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
    }

    @Test
    void mapsStorageDuplicateToConflict() throws Exception {
        when(accounts.insert(eq(ACCOUNT), anyString(), eq(Role.LEARNER)))
                .thenThrow(new DuplicateKeyException("fixture unique-key conflict"));

        mvc.perform(withCsrf("/auth/register", credentials(ACCOUNT, SAMPLE_PASSWORD), csrf(null)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ACCOUNT_EXISTS"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "Aaaa", "0aaa", "aaaa-b", "aäaa", "abcd ", "aabcdefghijklmnopqrstuvwxyz012345"})
    void rejectsAccountCodesOutsideFrozenFormat(String accountCode) throws Exception {
        rejectAccount(accountCode, SAMPLE_PASSWORD);
    }

    @ParameterizedTest
    @MethodSource("invalidPasswords")
    void rejectsPasswordOutsideCodePointByteOrNulBoundary(String password) throws Exception {
        rejectAccount(ACCOUNT, password);
    }

    private static Stream<String> invalidPasswords() {
        return Stream.of("😀".repeat(11), "x".repeat(65), "😀".repeat(18) + "x", "a".repeat(12) + '\0');
    }

    @Test
    void acceptsInclusiveAccountLengthAndUnicodeByteLimits() throws Exception {
        registerBoundary("a0_9", "界".repeat(12));
        registerBoundary("a".repeat(32), "x".repeat(64));
        registerBoundary("another_learner", "😀".repeat(18));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"accountCode\":\"test_learner\",\"password\":\"sample phrase\",\"role\":\"ADMIN\"}",
            "{\"accountCode\":\"test_learner\",\"password\":\"sample phrase\",\"userId\":\"17\"}",
            "{\"accountCode\":\"test_learner\",\"accountCode\":\"override\",\"password\":\"sample phrase\"}",
            "{\"accountCode\":1234,\"password\":\"sample phrase\"}",
            "{\"accountCode\":\"test_learner\",\"password\":null}",
            "{\"accountCode\":\"test_learner\"}",
            "{\"accountCode\":"
    })
    void rejectsInvalidRegistrationJsonBeforeWriting(String body) throws Exception {
        mvc.perform(withCsrf("/auth/register", body, csrf(null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
        verifyNoInteractions(accounts);
    }

    @Test
    void loginRotatesSessionAndCsrfAndLogoutInvalidatesSession() throws Exception {
        Actor learner = learner(true);
        stubLogin(learner);
        Csrf anonymous = csrf(null);
        String previousSessionId = anonymous.session().getId();

        MvcResult login = mvc.perform(withCsrf("/auth/login", credentials(ACCOUNT, SAMPLE_PASSWORD), anonymous))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value("17"))
                .andExpect(jsonPath("$.data.role").value("LEARNER"))
                .andReturn();

        MockHttpSession authenticated = session(login);
        assertThat(authenticated.getId()).isNotEqualTo(previousSessionId);
        assertThat(authenticated.getMaxInactiveInterval()).isEqualTo(1800);
        mvc.perform(get(API + "/users/me").session(authenticated))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accountCode").value(ACCOUNT))
                .andExpect(jsonPath("$.data.length()").value(3));

        mvc.perform(withCsrf("/auth/logout", "{}", new Csrf(authenticated, anonymous.header(), anonymous.token())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("CSRF_INVALID"));

        Csrf authenticatedCsrf = csrf(authenticated);
        mvc.perform(withCsrf("/auth/logout", "{}", authenticatedCsrf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.loggedOut").value(true));
        assertThat(authenticated.isInvalid()).isTrue();
        mvc.perform(get(API + "/users/me")).andExpect(status().isUnauthorized());
    }

    @Test
    void wrongPasswordAndUnknownUserReturnTheSamePublicError() throws Exception {
        stubLogin(learner(true));
        Csrf csrf = csrf(null);

        JsonNode wrongPassword = invalidLogin(ACCOUNT, SAMPLE_PASSWORD.trim(), csrf);
        JsonNode unknownUser = invalidLogin("missing_user", SAMPLE_PASSWORD, csrf);

        assertThat(wrongPassword).isEqualTo(unknownUser);
        mvc.perform(get(API + "/users/me").session(csrf.session()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void registrationAndLoginRequireCsrfBeforeAccessingStorage() throws Exception {
        for (String path : new String[]{"/auth/register", "/auth/login"}) {
            mvc.perform(post(API + path).contentType(MediaType.APPLICATION_JSON)
                            .content(credentials(ACCOUNT, SAMPLE_PASSWORD)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("CSRF_INVALID"));
        }
        verifyNoInteractions(accounts);
    }

    @Test
    void blocksRegistrationWhenAnIdentityIsAlreadyAuthenticated() throws Exception {
        Csrf csrf = csrf(login(learner(true)));

        mvc.perform(withCsrf("/auth/register", credentials("another_learner", SAMPLE_PASSWORD), csrf))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    @Test
    void isolatesAdminRoutesFromLearnersAndPracticeRoutesFromAdmins() throws Exception {
        mvc.perform(get(API + "/admin/questions").session(login(learner(true))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

        MockHttpSession admin = login(new Actor(18, "test_admin", Role.ADMIN, true));
        mvc.perform(get(API + "/practice/sessions/active").session(admin))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        mvc.perform(get(API + "/users/me").session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role").value("ADMIN"));
    }

    @Test
    void disablingAccountInvalidatesItsExistingSession() throws Exception {
        MockHttpSession authenticated = login(learner(true));
        when(accounts.findActorById(17)).thenReturn(Optional.of(learner(false)));

        mvc.perform(get(API + "/users/me").session(authenticated))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
        assertThat(authenticated.isInvalid()).isTrue();
    }

    @Test
    void expiresAtThirtyMinutesFromMostRecentAuthenticatedActivity() throws Exception {
        MockHttpSession authenticated = login(learner(true));
        now = START.plus(Duration.ofMinutes(30)).minusSeconds(1);
        expectActive(authenticated);

        now = now.plus(Duration.ofMinutes(30));
        mvc.perform(get(API + "/users/me").session(authenticated))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
    }

    @Test
    void expiresAtTwelveHoursDespiteContinuedAuthenticatedActivity() throws Exception {
        MockHttpSession authenticated = login(learner(true));
        for (int minutes = 25; minutes < 720; minutes += 25) {
            now = START.plus(Duration.ofMinutes(minutes));
            expectActive(authenticated);
        }
        now = START.plus(Duration.ofHours(12)).minusSeconds(1);
        expectActive(authenticated);

        now = START.plus(Duration.ofHours(12));
        mvc.perform(get(API + "/users/me").session(authenticated))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHENTICATED"));
    }

    private void expectActive(MockHttpSession authenticated) throws Exception {
        mvc.perform(get(API + "/users/me").session(authenticated))
                .andExpect(status().isOk());
    }

    private void rejectAccount(String accountCode, String password) throws Exception {
        mvc.perform(withCsrf("/auth/register", credentials(accountCode, password), csrf(null)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("INVALID_ACCOUNT"));
        verifyNoInteractions(accounts);
    }

    private void registerBoundary(String accountCode, String password) throws Exception {
        when(accounts.insert(eq(accountCode), anyString(), eq(Role.LEARNER)))
                .thenReturn(new Actor(19, accountCode, Role.LEARNER, true));
        mvc.perform(withCsrf("/auth/register", credentials(accountCode, password), csrf(null)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.accountCode").value(accountCode));
    }

    private JsonNode invalidLogin(String accountCode, String password, Csrf csrf) throws Exception {
        MvcResult result = mvc.perform(withCsrf("/auth/login", credentials(accountCode, password), csrf))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_CREDENTIALS"))
                .andReturn();
        return json.readTree(result.getResponse().getContentAsByteArray()).path("error");
    }

    private MockHttpSession login(Actor actor) throws Exception {
        stubLogin(actor);
        return session(mvc.perform(withCsrf("/auth/login", credentials(actor.accountCode(), SAMPLE_PASSWORD), csrf(null)))
                .andExpect(status().isOk())
                .andReturn());
    }

    private void stubLogin(Actor actor) {
        when(accounts.findByCode(actor.accountCode())).thenReturn(Optional.of(new UserAccount(actor, SAMPLE_HASH)));
        when(accounts.findActorById(actor.id())).thenReturn(Optional.of(actor));
    }

    private Actor learner(boolean enabled) {
        return new Actor(17, ACCOUNT, Role.LEARNER, enabled);
    }

    private String credentials(String accountCode, String password) throws Exception {
        return json.writeValueAsString(Map.of("accountCode", accountCode, "password", password));
    }

    private MockHttpServletRequestBuilder withCsrf(String path, String body, Csrf csrf) {
        return post(API + path).session(csrf.session()).header(csrf.header(), csrf.token())
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private Csrf csrf(MockHttpSession priorSession) throws Exception {
        MockHttpServletRequestBuilder request = get(API + "/auth/csrf");
        if (priorSession != null) {
            request.session(priorSession);
        }
        MvcResult result = mvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andExpect(jsonPath("$.data.headerName").isNotEmpty())
                .andExpect(jsonPath("$.data.parameterName").isNotEmpty())
                .andReturn();
        JsonNode data = json.readTree(result.getResponse().getContentAsByteArray()).path("data");
        return new Csrf(session(result), data.path("headerName").asText(), data.path("token").asText());
    }

    private MockHttpSession session(MvcResult result) {
        MockHttpSession session = (MockHttpSession) result.getRequest().getSession(false);
        assertThat(session).isNotNull();
        return session;
    }

    private record Csrf(MockHttpSession session, String header, String token) {}
}
