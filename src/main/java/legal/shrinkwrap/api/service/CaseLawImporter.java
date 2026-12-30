package legal.shrinkwrap.api.service;

import jakarta.annotation.PostConstruct;
import legal.shrinkwrap.api.adapter.ris.RisSearchParameterCaseLaw;
import legal.shrinkwrap.api.adapter.ris.RisSoapAdapter;
import legal.shrinkwrap.api.adapter.ris.dto.RisCourt;
import legal.shrinkwrap.api.adapter.ris.dto.RisJudikaturResult;
import legal.shrinkwrap.api.adapter.ris.dto.RisSearchResult;
import legal.shrinkwrap.api.persistence.entity.CaseLawEntity;
import legal.shrinkwrap.api.persistence.repo.CaseLawRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.IOUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.Year;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
@Slf4j
public class CaseLawImporter {
    //the daily import retries failing RIS calls until this time, the rest is left to the next run
    private static final ZoneId RIS_ZONE = ZoneId.of("Europe/Vienna");
    private static final LocalTime IMPORT_DEADLINE = LocalTime.of(16, 0);
    private static final Duration FIRST_BACKOFF = Duration.ofMinutes(1);
    private static final Duration MAX_BACKOFF = Duration.ofMinutes(30);

    /**
     * When the nightly import of changed decisions runs. Public because answers about a decision
     * are cached until then. No zone is given, so it runs in the zone of the JVM.
     */
    public static final String UPDATE_CRON = "0 30 3 * * *";

    //summaries from this model are created again once there are no new cases left
    private static final String AI_MODEL_TO_REDO = "gpt-4o-mini";

    private final DocumentService documentService;
    private final RisSoapAdapter risSoapAdapter;
    private final CaseLawRepository caseLawRepository;
    private final CaselawAnalyzerService caselawAnalyzerService;

    private final CommonSentenceService commonSentenceService;
    private final ResourceLoader resourceLoader;

    /**
     * Switches off everything case law does on its own: the nightly import of changed decisions
     * and the summaries generated in the evening, which is where the tokens are spent.
     */
    @Value("${enable-judicature:true}")
    boolean judicatureEnabled = true;

    //@PostConstruct
    public void initDB() {
        log.info("performing initial import for all years up to current year");
        //change to actual last date
        for (int i=2026; i<=Year.now().getValue(); i++) {
            doInitialImportFor(Year.of(i));
        }
    }

    //@PostConstruct
    public void redoText() {
        new Thread(() -> documentService.regenerateTextConversion(false)).start();
    }

    //@PostConstruct
    public void importCommonSentences() throws IOException {
        Resource resource = resourceLoader.getResource("classpath:common-sentences.txt");
        String s = IOUtils.toString(resource.getInputStream(), StandardCharsets.UTF_8);
        new Thread(() -> commonSentenceService.importFromECLITextFile(s)).start();
    }


    @Scheduled(cron = UPDATE_CRON)
    public void updateLatestDocuments() {
        if (!judicatureEnabled) {
            log.info("Skipping case law update, enable-judicature=false");
            return;
        }
        ZonedDateTime deadline = ZonedDateTime.now(RIS_ZONE).with(IMPORT_DEADLINE);

        for (RisCourt court : RisCourt.values()) {
            RisSearchResult results = retryOnRisError("search for " + court.name(), deadline,
                    () -> risSoapAdapter.findCaseLawDocuments(
                            RisSearchParameterCaseLaw.builder()
                                    .court(court)
                                    .changedInLastXDays(5)
                                    .judikaturTyp(new RisSearchParameterCaseLaw.JudikaturTyp(false, true))
                                    .build()
                    ));
            if (results == null) {
                continue;
            }

            for (RisJudikaturResult result : results.getJudikaturResults()) {
                retryOnRisError("import of " + result.getMetadaten().getId(), deadline,
                        () -> documentService.importJudikaturResult(result));
            }
            log.info("import done for " + court.name() + " with " + results.getJudikaturResults().size() + " documents");
        }
    }

    /**
     * Retries a failing RIS call with a wait doubling from one minute up to {@link #MAX_BACKOFF}, so that the
     * server can recover and a soft-ban of our address expires. Gives up when the next wait would end after the
     * deadline, the missing documents are then picked up by the next daily run. 4xx answers (e.g. 404 for a
     * document that is gone) are not retried.
     *
     * @return the result of the call, or null if it kept failing
     */
    private <T> T retryOnRisError(String description, ZonedDateTime deadline, Supplier<T> call) {
        Duration wait = FIRST_BACKOFF;

        //try again and again until the call succeeds, the deadline is reached or retrying is pointless
        while (true) {
            try {
                return call.get();
            } catch (HttpClientErrorException e) {
                //4xx, e.g. 404 for a document that is gone - that will not get better by waiting
                log.error("Skipping {}, RIS answered {}", description, e.getStatusCode(), e);
                if (e.getStatusCode().value() != 429) {
                    // retry like transient RIS error
                    return null;
                }
            } catch (RuntimeException e) {
                if (ZonedDateTime.now(RIS_ZONE).plus(wait).isAfter(deadline)) {
                    log.error("Skipping {}, still failing at the deadline {}", description, deadline, e);
                    return null;
                }

                log.warn("Retrying {} in {} minutes: {}", description, wait.toMinutes(), e.toString());
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return null;
                }

                //wait twice as long before the next try, but never longer than MAX_BACKOFF
                wait = wait.multipliedBy(2);
                if (wait.compareTo(MAX_BACKOFF) > 0) {
                    wait = MAX_BACKOFF;
                }
            }
        }
    }

    public void doInitialImportFor(Year year) {
        log.info("performing initial import for year " + year);
        for (RisCourt court : RisCourt.values()) {
            RisSearchResult results = risSoapAdapter.findCaseLawDocuments(
                    RisSearchParameterCaseLaw.builder()
                            .court(court)
                            .year(year)
                            .judikaturTyp(new RisSearchParameterCaseLaw.JudikaturTyp(false, true))
                            .build()
            );

            for (RisJudikaturResult result : results.getJudikaturResults()) {
                documentService.importJudikaturResult(result);
            }
        }
    }

    @Scheduled(cron = "0 30 22 * * *")
    public void doSummariesForCases() {
        if (!judicatureEnabled) {
            log.info("Skipping summary generation, enable-judicature=false");
            return;
        }
        doSummariesForCases(List.of("OGH"));
    }

    public void doSummariesForCases(Collection<String> courts) {
        if (courts == null || courts.isEmpty()) {
            log.warn("Skipping summary generation, no courts given");
            return;
        }

        //end of the daily time window, taken once so that a run reaching into the next day also stops
        final LocalDateTime deadline = LocalDateTime.of(LocalDate.now(), LocalTime.of(23, 50));

        //new cases first; if limits allow, continue with the oldest cases that have an outdated summary
        if (doSummariesForCases(courts, deadline, false)) {
            doSummariesForCases(courts, deadline, true);
        }
    }

    private List<CaseLawEntity> findCasesForSummary(long afterId, Collection<String> courts, boolean redo, Limit limit) {
        return redo
                ? caseLawRepository.findCaseLawWithSummaryByModelAfter(afterId, courts, AI_MODEL_TO_REDO, limit)
                : caseLawRepository.findCaseLawWithoutSummaryAfter(afterId, courts, limit);
    }

    /** @return true if all cases were processed, false if the run was stopped before (limits, interrupted) */
    private boolean doSummariesForCases(Collection<String> courts, LocalDateTime deadline, boolean redo) {
        final int maxParallel = 2;
        final int pageSize = 100;
        AtomicInteger createdSummaries = new AtomicInteger(0);
        AtomicInteger failedSummaries = new AtomicInteger(0);

        Function<CaseLawEntity, Boolean> fct = entity -> {
            //check if token limit still not reached
            if (CaselawAnalyzerService.AI_MODEL_FILL_DAILY_TOKENS < caselawAnalyzerService.getSpentTokensToday()) {
                log.info("Stopping summary generation, daily token limit reached");
                return false;
            }

            //check if still before the deadline
            if (LocalDateTime.now().isAfter(deadline)) {
                log.info("Stopping summary generation, deadline {} reached", deadline);
                return false;
            }

            //if both conditions are met, then do summary
            try {
                if (redo) {
                    documentService.redoSummary(entity);
                } else {
                    documentService.getDocumentForEntity(entity, false);
                }
                createdSummaries.incrementAndGet();
            } catch (Exception e) {
                //a single broken case must not stop the whole run
                log.error("Failed to create case law summary for id {} / ecli {}", entity.getId(), entity.getEcli(), e);
                failedSummaries.incrementAndGet();
            }

            return true;
        };

        boolean shouldStop = false;
        int processedPages = 0;
        //each page continues after the highest id of the previous one, so cases without a summary
        //afterwards (too short, failed) are not read again in this run
        long lastId = 0L;
        List<CaseLawEntity> caseLaws = findCasesForSummary(lastId, courts, redo, Limit.of(pageSize));

        log.info("Starting summary generation for courts {} (redo {}: {}), {} cases without summary, {} results per page",
                courts, AI_MODEL_TO_REDO, redo, caseLawRepository.countCaseLawWithoutSummary(courts), pageSize);

        while (!shouldStop && !caseLaws.isEmpty()) {
            //execute at most maxParallel at once
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var completionService = new ExecutorCompletionService<Boolean>(executor);
                Iterator<CaseLawEntity> iterator = caseLaws.iterator();

                int runningTasks = 0;

                while (runningTasks < maxParallel && iterator.hasNext()) {
                    CaseLawEntity caseLaw = iterator.next();
                    completionService.submit(() -> fct.apply(caseLaw));
                    runningTasks++;
                }

                while (runningTasks > 0 && !shouldStop) {
                    try {
                        Boolean result = completionService.take().get();
                        runningTasks--;

                        if (Boolean.FALSE.equals(result)) {
                            shouldStop = true;
                            executor.shutdown();
                            break;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        executor.shutdown();
                        shouldStop = true;
                        break;
                    } catch (ExecutionException e) {
                        log.error("Failed to create case law summary", e);
                        failedSummaries.incrementAndGet();
                        runningTasks--;
                    }

                    if (!shouldStop && iterator.hasNext()) {
                        CaseLawEntity caseLaw = iterator.next();
                        completionService.submit(() -> fct.apply(caseLaw));
                        runningTasks++;
                    }
                }
            }

            lastId = caseLaws.getLast().getId();
            log.info("Page {} finished, {} results processed up to id {}, {} summaries created and {} failed in this run",
                    processedPages, caseLaws.size(), lastId, createdSummaries.get(), failedSummaries.get());
            processedPages++;

            if (!shouldStop) {
                caseLaws = findCasesForSummary(lastId, courts, redo, Limit.of(pageSize));
            }
        }

        log.info("Summary generation finished, {} summaries created, {} failed, {} pages processed, {} cases without summary left",
                createdSummaries.get(), failedSummaries.get(), processedPages, caseLawRepository.countCaseLawWithoutSummary(courts));
        return !shouldStop;
    }
}
