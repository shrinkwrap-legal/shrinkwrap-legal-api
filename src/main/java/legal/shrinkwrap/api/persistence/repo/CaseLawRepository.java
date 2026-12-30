package legal.shrinkwrap.api.persistence.repo;

import legal.shrinkwrap.api.persistence.entity.CaseLawEntity;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Optional;


public interface CaseLawRepository  extends JpaRepository<CaseLawEntity, Long> {
    Optional<CaseLawEntity> findCaseLawEntityByEcli(String ecli);

    Optional<CaseLawEntity> findCaseLawEntityByDocNumber(String docNumber);

    @Query("SELECT c FROM CaseLawEntity c WHERE NOT EXISTS (SELECT a FROM CaseLawAnalysisEntity a WHERE a.caseLaw = c)")
    Page<CaseLawEntity> findCaseLawWithoutAnalysis(Pageable pageable);

    /**
     * Keyset pagination: continues after the last id of the previous page instead of using an offset,
     * so cases that never get a summary are only read once per run and no count query is issued
     */
    @Query("SELECT c FROM CaseLawEntity c WHERE c.id > :afterId and c.court in :courts and NOT EXISTS (SELECT a FROM CaseLawAnalysisEntity a WHERE a.caseLaw = c AND a.analysisType = 'summary') ORDER BY c.id")
    List<CaseLawEntity> findCaseLawWithoutSummaryAfter(long afterId, Collection<String> courts, Limit limit);

    /** Like {@link #findCaseLawWithoutSummaryAfter}, but for cases whose current summary is from the given model, oldest first */
    @Query("SELECT c FROM CaseLawEntity c WHERE c.id > :afterId and c.court in :courts and EXISTS (SELECT a FROM CaseLawAnalysisEntity a WHERE a.caseLaw = c AND a.analysisType = 'summary' AND a.aiModel = :aiModel) ORDER BY c.id")
    List<CaseLawEntity> findCaseLawWithSummaryByModelAfter(long afterId, Collection<String> courts, String aiModel, Limit limit);

    @Query("SELECT count(c) FROM CaseLawEntity c WHERE NOT EXISTS (SELECT a FROM CaseLawAnalysisEntity a WHERE a.caseLaw = c AND a.analysisType = 'summary') and c.court in :courts")
    long countCaseLawWithoutSummary(Collection<String> courts);
}
