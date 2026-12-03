package ru.pmanilov;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import ru.pmanilov.subject.SubjectController;
import ru.pmanilov.subject.SubjectService;
import ru.pmanilov.subject.SubjectService.SubjectStatus;
import ru.pmanilov.subject.SubjectService.SubjectView;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.http.MediaType.TEXT_PLAIN;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SubjectInputTest {

    private final SubjectService subjects = mock(SubjectService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new SubjectController(subjects)).build();

    @ParameterizedTest
    @ValueSource(strings = {"\\u0000", "\\uD800", "\\uDC00"})
    void rejectsUnstorableTitleBeforeCallingTheService(String invalidEscape) throws Exception {
        mvc.perform(post("/subjects").contentType(APPLICATION_JSON)
                        .content("{\"title\":\"Alpha" + invalidEscape + "Beta\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(subjects);
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "123", "1.5", "[]", "{}"})
    void rejectsNonStringTitleBeforeCallingTheService(String title) throws Exception {
        mvc.perform(post("/subjects").contentType(APPLICATION_JSON).content("{\"title\":" + title + "}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(subjects);
    }

    @Test
    void rejectsUnsupportedAcceptBeforeMutatingSubjects() throws Exception {
        mvc.perform(post("/subjects").contentType(APPLICATION_JSON).accept(TEXT_PLAIN)
                        .content("{\"title\":\"Example\"}"))
                .andExpect(status().isNotAcceptable());
        mvc.perform(post("/subjects/{id}/submit", UUID.randomUUID()).accept(TEXT_PLAIN))
                .andExpect(status().isNotAcceptable());
        verifyNoInteractions(subjects);
    }

    @Test
    void locationIncludesTheContextPath() throws Exception {
        UUID id = UUID.randomUUID();
        when(subjects.create("Example")).thenReturn(new SubjectView(id, "Example", SubjectStatus.DRAFT, null));

        mvc.perform(post("/api/subjects").contextPath("/api").contentType(APPLICATION_JSON)
                        .content("{\"title\":\"Example\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/subjects/" + id));
    }

    @Test
    void rejectsShortenedUuidOnBothRoutes() throws Exception {
        mvc.perform(get("/subjects/1-1-1-1-1")).andExpect(status().isBadRequest());
        mvc.perform(post("/subjects/1-1-1-1-1/submit")).andExpect(status().isBadRequest());
        verifyNoInteractions(subjects);
    }

    @Test
    void acceptsStandardUuidWithUppercaseHexDigits() throws Exception {
        String uppercaseId = "ABCDEF12-3456-7890-ABCD-EF1234567890";
        UUID id = UUID.fromString(uppercaseId);
        when(subjects.get(id)).thenReturn(new SubjectView(id, "Example", SubjectStatus.DRAFT, null));

        mvc.perform(get("/subjects/{id}", uppercaseId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id.toString()));
    }
}
