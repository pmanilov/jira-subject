package ru.pmanilov.subject;

import java.util.UUID;

import jakarta.persistence.EntityManager;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class SubjectService {

    private final SubjectRepository repository;
    private final EntityManager entities;

    public SubjectService(SubjectRepository repository, EntityManager entities) {
        this.repository = repository;
        this.entities = entities;
    }

    @Transactional
    public SubjectView create(String title) {
        UUID id = UUID.randomUUID();
        entities.persist(new Subject(id, title));
        return new SubjectView(id, title, SubjectStatus.DRAFT, null);
    }

    @Transactional
    public SubjectView submit(UUID id) {
        if (repository.markSubmitted(id, SubjectStatus.SUBMITTED, SubjectStatus.DRAFT) != 0) {
            repository.enqueueReview(id);
        }
        return findView(id);
    }

    @Transactional(readOnly = true)
    public SubjectView get(UUID id) {
        return findView(id);
    }

    private SubjectView findView(UUID id) {
        SubjectView view = repository.findView(id);
        if (view == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return view;
    }

    public enum SubjectStatus { DRAFT, SUBMITTED }

    public record SubjectView(UUID id, String title, SubjectStatus status, String jiraIssueKey) {}
}
