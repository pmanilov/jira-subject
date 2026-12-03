package ru.pmanilov.subject;

import java.util.UUID;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import ru.pmanilov.subject.SubjectService.SubjectStatus;
import ru.pmanilov.subject.SubjectService.SubjectView;

interface SubjectRepository extends Repository<Subject, UUID> {

    @Query("""
            select new ru.pmanilov.subject.SubjectService$SubjectView(s.id, s.title, s.status, o.jiraIssueKey)
            from Subject s left join JiraOutboxEntry o on o.subjectId = s.id
            where s.id = :id
            """)
    SubjectView findView(@Param("id") UUID id);

    @Modifying
    @Query("""
            update Subject s set s.status = :submitted where s.id = :id and s.status = :draft
            """)
    int markSubmitted(@Param("id") UUID id, @Param("submitted") SubjectStatus submitted,
            @Param("draft") SubjectStatus draft);

    @Modifying
    @Query("insert into JiraOutboxEntry (subjectId) values (:id)")
    void enqueueReview(@Param("id") UUID id);
}
