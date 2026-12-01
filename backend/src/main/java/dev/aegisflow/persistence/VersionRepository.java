package dev.aegisflow.persistence;
import org.springframework.data.repository.Repository;
import java.util.Optional;
public interface VersionRepository extends Repository<WorkflowVersion,WorkflowVersion.Key> {
    Optional<WorkflowVersion> findById(WorkflowVersion.Key id);
}
