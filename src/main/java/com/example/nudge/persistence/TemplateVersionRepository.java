package com.example.nudge.persistence;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import com.example.nudge.persistence.TemplateVersion;

public interface TemplateVersionRepository extends JpaRepository<TemplateVersion, UUID> {
    Optional<TemplateVersion> findByTemplateIdAndVersionNo(UUID templateId, int versionNo);

    Optional<TemplateVersion> findFirstByTemplateIdAndStatusOrderByVersionNoDesc(UUID templateId, String status);

    @Query("select coalesce(max(v.versionNo), 0) from TemplateVersion v where v.templateId = :templateId")
    int latestVersion(UUID templateId);
}
