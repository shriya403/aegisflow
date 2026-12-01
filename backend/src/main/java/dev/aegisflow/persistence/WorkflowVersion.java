package dev.aegisflow.persistence;
import dev.aegisflow.workflow.Graph;
import jakarta.persistence.*;
import java.io.Serializable;
import java.time.Instant;
import java.util.*;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity @Immutable @Table(name="workflow_versions")
public class WorkflowVersion {
    @Embeddable public record Key(@Column(name="workflow_id") UUID workflowId,int version) implements Serializable {}
    @EmbeddedId private Key id;
    @JdbcTypeCode(SqlTypes.JSON) @Column(columnDefinition="jsonb") private Graph.Definition definition;
    @Column(name="created_at") private Instant createdAt;
    protected WorkflowVersion() {}
    public Graph.Definition definition(){return definition;}
    public Instant createdAt(){return createdAt;}
}
