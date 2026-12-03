package ru.pmanilov.subject;

import java.net.URI;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import ru.pmanilov.subject.SubjectService.SubjectView;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

@RestController
@RequestMapping(value = "/subjects", produces = APPLICATION_JSON_VALUE)
public class SubjectController {

    private final SubjectService subjects;

    public SubjectController(SubjectService subjects) {
        this.subjects = subjects;
    }

    @PostMapping
    public ResponseEntity<SubjectView> create(@Valid @RequestBody CreateSubject request) {
        SubjectView subject = subjects.create(request.title());
        String path = ServletUriComponentsBuilder.fromCurrentServletMapping()
                .path("/subjects/{id}").buildAndExpand(subject.id()).getPath();
        return ResponseEntity.created(URI.create(path)).body(subject);
    }

    @PostMapping("/{id}/submit")
    public SubjectView submit(@PathVariable String id) {
        return subjects.submit(parseId(id));
    }

    @GetMapping("/{id}")
    public SubjectView get(@PathVariable String id) {
        return subjects.get(parseId(id));
    }

    private static UUID parseId(String text) {
        UUID id;
        try {
            id = UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid subject UUID", e);
        }
        if (!id.toString().equalsIgnoreCase(text)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid subject UUID");
        }
        return id;
    }

    public record CreateSubject(
            @NotBlank @Size(max = 120)
            @Pattern(regexp = "[^\\x00\\p{Cs}]*", message = "must not contain NUL or unpaired surrogates")
            @JsonDeserialize(using = TitleDeserializer.class)
            String title) {}

    static final class TitleDeserializer extends ValueDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return context.reportInputMismatch(String.class, "title must be a JSON string");
            }
            return parser.getString();
        }
    }
}
