package ru.pmanilov.subject;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import ru.pmanilov.subject.SubjectService.SubjectStatus;

@Entity
@Table(name = "subjects")
class Subject {
    @Id
    private UUID id;

    @Column(nullable = false, columnDefinition = "text")
    private String title;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "text")
    private SubjectStatus status;

    protected Subject() {}

    Subject(UUID id, String title) {
        this.id = id;
        this.title = title;
        this.status = SubjectStatus.DRAFT;
    }
}
