package legal.shrinkwrap.api.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.errors.RateLimitException;
import legal.shrinkwrap.api.adapter.HtmlDownloadService;
import legal.shrinkwrap.api.adapter.ris.RisSearchParameterCaseLaw;
import legal.shrinkwrap.api.adapter.ris.RisSoapAdapter;
import legal.shrinkwrap.api.adapter.ris.dto.RisCourt;
import legal.shrinkwrap.api.adapter.ris.dto.RisJudikaturMetadaten;
import legal.shrinkwrap.api.adapter.ris.dto.RisJudikaturResult;
import legal.shrinkwrap.api.adapter.ris.dto.RisSearchResult;
import legal.shrinkwrap.api.dataset.CaseLawDataset;
import legal.shrinkwrap.api.dto.*;
import legal.shrinkwrap.api.persistence.entity.CaseLawAnalysisEntity;
import legal.shrinkwrap.api.persistence.entity.CaseLawEmbeddingEntity;
import legal.shrinkwrap.api.persistence.entity.CaseLawEntity;
import legal.shrinkwrap.api.persistence.repo.CaseLawAnalysisRepository;
import legal.shrinkwrap.api.persistence.repo.CaseLawRepository;
import legal.shrinkwrap.api.python.ShrinkwrapPythonRestService;
import legal.shrinkwrap.api.utils.PandocTextWrapper;
import legal.shrinkwrap.api.utils.SentenceHashingTools;
import lombok.extern.slf4j.Slf4j;
import org.apache.logging.log4j.util.Strings;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
@Slf4j
public class DocumentServiceImpl implements DocumentService {

    private final RisSoapAdapter risSoapAdapter;

    private final HtmlDownloadService htmlDownloadService;

    private final CaselawTextService caselawTextService;

    private final FileHandlingService fileHandlingService;

    private final ShrinkwrapPythonRestService shrinkwrapPythonRestService;

    private final CaseLawRepository caseLawRepository;

    private final CaseLawAnalysisRepository caseLawAnalysisRepository;

    private final CaselawAnalyzerService caselawAnalyzerService;

    private final CaseLawEmbeddingService caseLawEmbeddingService;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Set<Long> locksByCaselawId = Collections.newSetFromMap(new ConcurrentHashMap<>());

    @Value("${download-missing-judicature}")
    private Boolean downloadMissing;

    @Value("${enable-judicature:true}")
    private boolean judicatureEnabled = true;

    @Value("${min-words-for-summary}")
    private Integer minWordsForSummary;

    @Value("${generate-embeddings}")
    private Boolean generateEmbeddings;

    private final ObjectMapper objectMapper = new ObjectMapper();

    public DocumentServiceImpl(RisSoapAdapter risSoapAdapter, HtmlDownloadService htmlDownloadService, CaselawTextService caselawTextService, FileHandlingService fileHandlingService, ShrinkwrapPythonRestService shrinkwrapPythonRestService, CaseLawRepository caseLawRepository, CaseLawAnalysisRepository caseLawAnalysisRepository, CaselawAnalyzerService caselawAnalyzerService, CaseLawEmbeddingService caseLawEmbeddingService) {
        this.risSoapAdapter = risSoapAdapter;
        this.htmlDownloadService = htmlDownloadService;
        this.caselawTextService = caselawTextService;
        this.fileHandlingService = fileHandlingService;
        this.shrinkwrapPythonRestService = shrinkwrapPythonRestService;
        this.caseLawRepository = caseLawRepository;
        this.caseLawAnalysisRepository = caseLawAnalysisRepository;
        this.caselawAnalyzerService = caselawAnalyzerService;
        this.caseLawEmbeddingService = caseLawEmbeddingService;
    }

    @Override
    public CaseLawResponseDto getDocument(CaseLawRequestDto requestDto) {
        CaseLawEntity caseLawEntity;
        Optional<CaseLawEntity> dbEntity = Optional.empty();

        //try loading from repository
        if (requestDto.ecli() != null) {
            dbEntity = caseLawRepository.findCaseLawEntityByEcli(requestDto.ecli());
        }
        if (dbEntity.isEmpty() && requestDto.docNumber() != null) {
            dbEntity = caseLawRepository.findCaseLawEntityByDocNumber(requestDto.docNumber());
        }

        //if no match, get from RIS, and save to db
        if (dbEntity.isEmpty()) {
            if (!downloadMissing || !judicatureEnabled) {
                //no downloading - so nothing to return here
                return null;
            }
            CaseLawEntity entity = downloadCaseLaw(requestDto);
            caseLawEntity = caseLawRepository.save(entity);
        } else {
            caseLawEntity = dbEntity.get();
        }

        return getDocumentForEntity(caseLawEntity, requestDto.includePrompts() != null ? requestDto.includePrompts() : false, true, false);
    }

    @Override
    public CaseLawResponseDto getDocumentForEntity(CaseLawEntity caseLawEntity, boolean includePrompts) {
        return getDocumentForEntity(caseLawEntity, includePrompts, false, false);
    }

    @Override
    public void redoSummary(CaseLawEntity caseLawEntity) {
        getDocumentForEntity(caseLawEntity, false, false, true);
    }

    private CaseLawResponseDto getDocumentForEntity(CaseLawEntity caseLawEntity, boolean includePrompts, boolean placeholderOnRateLimit, boolean redoSummary) {
        CaseLawResponseDto ret = new CaseLawResponseDto();
        CaseLawMetadataDto metadata = new CaseLawMetadataDto();
        metadata.setUrl(caseLawEntity.getUrl());
        metadata.setEcli(caseLawEntity.getEcli());
        metadata.setCaseNumber(caseLawEntity.getCaseNumber());
        metadata.setCourt(caseLawEntity.getCourt());
        metadata.setOrgan(caseLawEntity.getOrgan());
        if (caseLawEntity.getDecisionDate() != null) {
            Date date = Date.from(caseLawEntity.getDecisionDate().atStartOfDay(ZoneId.of("UTC")).toInstant());
            metadata.setDecisionDate(date);
        }
        metadata.setDecisionType(caseLawEntity.getDecisionType());
        ret.setMetadata(metadata);

        Optional<CaseLawAnalysisEntity> textEntity = caseLawAnalysisRepository.findFirstByAnalysisTypeAndCaseLaw_IdOrderByAnalysisVersionDesc("text", caseLawEntity.getId());
        if (!textEntity.isPresent()) {
            CaseLawAnalysisEntity textAnalysisEntity = createTextConversion(caseLawEntity);
            caseLawAnalysisRepository.save(textAnalysisEntity);
            textEntity = Optional.of(textAnalysisEntity);

        }

        ret.setWordCount(textEntity.get().getWordCount());

        Optional<CaseLawAnalysisEntity> summary = caseLawAnalysisRepository.findFirstByAnalysisTypeAndCaseLaw_IdOrderByAnalysisVersionDesc("summary", caseLawEntity.getId());
        CaseLawEntity identicalCaseLawEntity = textEntity.get().getIdenticalTo();
        if (summary.isEmpty() && identicalCaseLawEntity != null) {
            summary = caseLawAnalysisRepository.findFirstByAnalysisTypeAndCaseLaw_IdOrderByAnalysisVersionDesc("summary", identicalCaseLawEntity.getId());
        }

        long caseLawId = identicalCaseLawEntity != null ? identicalCaseLawEntity.getId() : caseLawEntity.getId();
        boolean isBeingProcessed = !locksByCaselawId.add(caseLawId);
        if (isBeingProcessed) {
            try {
                //try for 120s, then do it anyway
                for (int i = 0; i < 10 * 120; i++) {
                    Thread.sleep(100);
                    if (locksByCaselawId.add(caseLawId)) {
                        break;
                    }
                    log.info("trying to acquire lock " + i + " for " + caseLawEntity.getCaseNumber());
                }

            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            } finally {
                //after breaking out of the semaphone - reload the (now existing) entity
                summary = caseLawAnalysisRepository.findFirstByAnalysisTypeAndCaseLaw_IdOrderByAnalysisVersionDesc("summary", caseLawEntity.getId());
                if (summary.isEmpty() && identicalCaseLawEntity != null) {
                    summary = caseLawAnalysisRepository.findFirstByAnalysisTypeAndCaseLaw_IdOrderByAnalysisVersionDesc("summary", identicalCaseLawEntity.getId());
                }
            }
        }

        try {
            if ((summary.isEmpty() || redoSummary) && ret.getWordCount() > minWordsForSummary &&
                    (
                    caseLawEntity.getApplicationType().equalsIgnoreCase(RisCourt.Justiz.toString()) ||
                            caseLawEntity.getApplicationType().equalsIgnoreCase(RisCourt.VfGH.toString()) ||
                            caseLawEntity.getApplicationType().equalsIgnoreCase(RisCourt.VwGH.toString()) ||
                            caseLawEntity.getApplicationType().equalsIgnoreCase(RisCourt.DSB.toString()) ||
                            caseLawEntity.getApplicationType().equalsIgnoreCase("dsk") ||
                            caseLawEntity.getApplicationType().equalsIgnoreCase(RisCourt.BVwG.toString()) ||
                            caseLawEntity.getApplicationType().equalsIgnoreCase(RisCourt.LVwG.toString()))) {
                CaselawAnalyzerService.SummaryAnalysis o;
                try {
                    o = this.analyzeCivilCaseLaw(caseLawEntity, textEntity.get());
                } catch (RateLimitException e) {
                    if (!placeholderOnRateLimit) {
                        throw e;
                    }
                    log.error("No summary for {}, AI answered {}", caseLawEntity.getDocNumber(), e.getMessage());
                    ret.setSummaryType("civilCase");
                    ret.setSummary(CaselawSummaryCivilCase.unavailable());
                    ret.setSummaryUnavailable(true);
                    return ret;
                }
                if (o != null) {
                    CaseLawAnalysisEntity analysisEntity = new CaseLawAnalysisEntity();
                    if (summary.isPresent()) {
                        //redo: the new summary belongs to the same case as the one it replaces
                        analysisEntity.setCaseLaw(summary.get().getCaseLaw());
                    } else if (identicalCaseLawEntity != null) {
                        analysisEntity.setCaseLaw(identicalCaseLawEntity);
                    } else {
                        analysisEntity.setCaseLaw(caseLawEntity);
                    }

                    analysisEntity.setAnalysisType("summary");
                    analysisEntity.setAnalysisVersion(1);
                    analysisEntity.setUserPrompt(o.userPrompt());
                    analysisEntity.setSystemPrompt(o.systemPrompt());
                    analysisEntity.setRemovedFromPrompt(o.removedFromPrompt());
                    analysisEntity.setAiModel(o.model());
                    analysisEntity.setDurationMs(o.durationMs());
                    analysisEntity.setAnalysisSubType(summarySubType(caseLawEntity));
                    try {
                        analysisEntity.setAnalysis(MAPPER.writeValueAsString(o.summary()));
                    } catch (JsonProcessingException e) {
                        throw new RuntimeException(e);
                    }
                    if (analysisEntity != null) {
                        if (redoSummary) {
                            //also sets the current summary to obsoleted
                            summary = Optional.of(caseLawAnalysisRepository.replaceSummary(analysisEntity));
                        } else {
                            summary = Optional.of(caseLawAnalysisRepository.save(analysisEntity));
                        }
                    }
                }
            }

            CaselawSummaryCivilCase summaryObj = null;
            if (summary.isPresent()) {
                try {
                    summaryObj = MAPPER.readValue(summary.get().getAnalysis(), CaselawSummaryCivilCase.class);
                    ret.setSummaryType("civilCase");
                    ret.setSummary(summaryObj);

                    if (includePrompts == true) {
                        CaseLawSummaryPromptsDto prompts = new CaseLawSummaryPromptsDto();
                        prompts.setUserPrompt(summary.get().getUserPrompt());
                        prompts.setSystemPrompt(summary.get().getSystemPrompt());
                        prompts.setRemovedFromPrompt(summary.get().getRemovedFromPrompt());
                        prompts.setModel(summary.get().getAiModel());
                        ret.setPrompts(prompts);
                    }
                } catch (JsonProcessingException e) {
                    throw new RuntimeException(e);
                }

                //not yet any action here
                if (generateEmbeddings && !caseLawEmbeddingService.hasEmbeddings(caseLawEntity)) {
                    CaseLawEmbeddingEntity embedding = caseLawEmbeddingService.getAndStoreVectorForCaseLawSummary(caseLawEntity, summaryObj);
                }

            }

            return ret;

        } finally {
            locksByCaselawId.remove(caseLawId);
        }
    }

    @Override
    public CaseLawEntity downloadCaseLaw(CaseLawRequestDto requestDto) {
        RisSearchParameterCaseLaw.RisSearchParameterCaseLawBuilder builder = RisSearchParameterCaseLaw.builder();
        builder.court(requestDto.court());
        builder.judikaturTyp(new RisSearchParameterCaseLaw.JudikaturTyp(false, true));
        if (requestDto.ecli() != null) {
            builder.ecli(requestDto.ecli());
        }
        else if (requestDto.docNumber() != null) {
            builder.docNumber(requestDto.docNumber());
        }

        RisSearchResult result = risSoapAdapter.findCaseLawDocuments(builder.build());
        if(result == null) {
            return null;
        }
        RisJudikaturResult judikaturResult = result.getJudikaturResults().getFirst();
        CaseLawEntity entity = mapJudikaturResultToEntity(judikaturResult);

        //html
        String htmlContent = htmlDownloadService.downloadHtml(entity.getHtmlUrl());
        String cleanHtml = caselawTextService.prepareRISCaseLawHtml(htmlContent);
        entity.setFullCleanHtml(cleanHtml);
        return entity;
    }

    @Override
    @Transactional(readOnly = true)
    public List<CaseLawResponseDto> findCaseLaw(String search, RisCourt court, LocalDate dateFrom, LocalDate dateTo) {
        String application;
        switch (court) {
            case BVwG -> application = "Bvwg";
            case LVwG -> application = "Lvwg";
            case Justiz -> application = "Justiz";
            case VfGH -> application = "Vfgh";
            case VwGH -> application = "Vwgh";
            case DSB -> application = "Dsk";
            case GBK -> application = "Gbk";
            default -> application = "Invalid";
        }


        List<CaseLawAnalysisEntity> matches = caseLawAnalysisRepository.searchPostgresFullText(search, application, dateFrom, dateTo, PageRequest.of(0,50));
        log.info("Found {} matches for {} search '{}'", matches.size(), application, search);


        //for all found entries, either get analysis entity (if already selected), or sort out
        // - at this point, we won't create new summaries for AI queries
        List<CaseLawAnalysisEntity> summaries = matches.stream().map(e -> {
            if (e.getAnalysisType().equals("summary")) {
                return e;
            }
            if (e.getAnalysisType().equals("text")) {
                Optional<CaseLawAnalysisEntity> summary = caseLawAnalysisRepository.findFirstByAnalysisTypeAndCaseLaw_IdOrderByAnalysisVersionDesc("summary", e.getCaseLaw().getId());
                if (summary.isPresent()) {
                    return summary.get();
                } else {
                    return null;
                }
            }
            return null;
        }).filter(e -> e != null).toList();
        log.info("Found {} summaries for search '{}'", summaries.size(), search);

        //deduplicate by case law: a single case has multiple analysis rows (e.g. its full text and
        // its summary, possibly several versions). When more than one matches the query, the steps
        // above resolve them all to the same summary, which would otherwise yield duplicate results.
        Set<Long> seenCaseLawIds = new LinkedHashSet<>();
        List<CaseLawAnalysisEntity> uniqueSummaries = summaries.stream()
                .filter(s -> seenCaseLawIds.add(s.getCaseLaw().getId()))
                .toList();
        if (uniqueSummaries.size() != summaries.size()) {
            log.info("Deduplicated {} summaries to {} unique cases for search '{}'", summaries.size(), uniqueSummaries.size(), search);
        }

        //return analysis from here
        return uniqueSummaries.stream().map(s -> this.getDocumentForEntity(s.getCaseLaw(), false)).toList();
    }

    /**
     * Deliberately without the list of courts that get a summary: a long decision of a court that
     * never gets one is then treated as unfinished and merely goes uncached, which costs nothing.
     */
    @Override
    public boolean isComplete(CaseLawResponseDto document) {
        return document != null
                && !document.isSummaryUnavailable()
                && (document.getSummary() != null
                || (document.getWordCount() != null && document.getWordCount() <= minWordsForSummary));
    }

    @Override
    public CaseLawFullTextDto getFullTextForEcli(String ecli) {
        Optional<CaseLawEntity> dbEntity = caseLawRepository.findCaseLawEntityByEcli(ecli);
        if (dbEntity.isEmpty()) {
            return null;
        }

        log.info("Retrieving full text for ECLI: {}", ecli);

        CaseLawEntity caseLawEntity = dbEntity.get();
        CaseLawFullTextDto ret = new CaseLawFullTextDto();
        CaseLawMetadataDto metadata = new CaseLawMetadataDto();
        metadata.setUrl(caseLawEntity.getUrl());
        metadata.setEcli(caseLawEntity.getEcli());
        metadata.setCaseNumber(caseLawEntity.getCaseNumber());
        metadata.setCourt(caseLawEntity.getCourt());
        metadata.setOrgan(caseLawEntity.getOrgan());
        if (caseLawEntity.getDecisionDate() != null) {
            Date date = Date.from(caseLawEntity.getDecisionDate().atStartOfDay(ZoneId.of("UTC")).toInstant());
            metadata.setDecisionDate(date);
        }
        metadata.setDecisionType(caseLawEntity.getDecisionType());
        ret.setMetadata(metadata);

        Optional<CaseLawAnalysisEntity> textEntity = caseLawAnalysisRepository.findFirstByAnalysisTypeAndCaseLaw_IdOrderByAnalysisVersionDesc("text", caseLawEntity.getId());
        if (textEntity.isPresent()) {
            ret.setFullText(textEntity.get().getFullText());
        }

        return ret;
    }

    private CaselawAnalyzerService.SummaryAnalysis analyzeCivilCaseLaw(CaseLawEntity caseLawEntity, CaseLawAnalysisEntity textEntity) {
        String text = textEntity.getFullText();
        CaselawAnalyzerService.SummaryAnalysis o = caselawAnalyzerService.summarizeCaselaw(text, caseLawEntity);

        return o;
    }

    public static CaseLawEntity mapJudikaturResultToEntity(RisJudikaturResult judikaturResult) {
        CaseLawEntity entity = new CaseLawEntity();
        RisJudikaturMetadaten metadata = judikaturResult.getJudikaturMetadaten();
        //general metadata
        entity.setDocNumber(judikaturResult.getMetadaten().getId());
        entity.setApplicationType(judikaturResult.getMetadaten().getApplicationType().value());
        entity.setUrl(judikaturResult.getMetadaten().getUrl());
        entity.setHtmlUrl(judikaturResult.getHtmlDocumentUrl());
        entity.setLastChangedDate(judikaturResult.getMetadaten().getChanged());
        entity.setPublishedDate(judikaturResult.getMetadaten().getPublished());
        entity.setOrgan(judikaturResult.getMetadaten().getOrgan());

        //judikatur specific metadata
        entity.setEcli(metadata.getEcli());
        entity.setCaseNumber(metadata.getGeschaeftszahl().getFirst());
        entity.setDecisionDate(metadata.getEntscheidungsdatum());

        if (judikaturResult.getJudikaturMetadaten().getVfghMetadaten() != null) {
            entity.setDecisionType(judikaturResult.getJudikaturMetadaten().getVfghMetadaten().getEntscheidungsart());
            entity.setCourt(judikaturResult.getJudikaturMetadaten().getVfghMetadaten().getGericht());
        }
        else if (judikaturResult.getJudikaturMetadaten().getVwghMetadaten() != null) {
            entity.setDecisionType(judikaturResult.getJudikaturMetadaten().getVwghMetadaten().getEntscheidungsart());
            entity.setCourt(judikaturResult.getJudikaturMetadaten().getVwghMetadaten().getGericht());
        }
        else if (judikaturResult.getJudikaturMetadaten().getLvwgMetadaten() != null) {
            entity.setDecisionType(judikaturResult.getJudikaturMetadaten().getLvwgMetadaten().getEntscheidungsart());
            entity.setCourt(judikaturResult.getJudikaturMetadaten().getLvwgMetadaten().getGericht());
        }
        else if (judikaturResult.getJudikaturMetadaten().getDskMetadaten() != null) {
            entity.setDecisionType(judikaturResult.getJudikaturMetadaten().getDskMetadaten().getEntscheidungsart());
            entity.setCourt(judikaturResult.getJudikaturMetadaten().getDskMetadaten().getGericht());
        }
        else if (judikaturResult.getJudikaturMetadaten().getBvwgMetadaten() != null) {
            entity.setDecisionType(judikaturResult.getJudikaturMetadaten().getBvwgMetadaten().getEntscheidungsart());
            entity.setCourt(judikaturResult.getJudikaturMetadaten().getBvwgMetadaten().getGericht());
        }
        else if (judikaturResult.getJudikaturMetadaten().getGbkMetadaten() != null) {
            entity.setDecisionType(judikaturResult.getJudikaturMetadaten().getGbkMetadaten().getEntscheidungsart());
            entity.setCourt(judikaturResult.getJudikaturMetadaten().getGbkMetadaten().getGericht());
        }
        else if (judikaturResult.getJudikaturMetadaten().getJustizMetadaten() != null) {
            entity.setDecisionType(judikaturResult.getJudikaturMetadaten().getJustizMetadaten().getEntscheidungsart());
            entity.setCourt(judikaturResult.getJudikaturMetadaten().getJustizMetadaten().getGericht());
        }


        entity.setMetadata(judikaturResult.getMetadaten().getFullResponseAsJson());

        return entity;
    }

    @Override
    public CaseLawDataset getCaselawDatasetForECLI(String ecli) {
        //ECLI:AT:VFGH:2024:E2499.2024
        //

        //GET some data from RIS
        RisSearchResult results = risSoapAdapter.findCaseLawDocuments(
                RisSearchParameterCaseLaw.builder()
                        .court(RisCourt.Justiz)
                        .ecli(ecli)
                        .judikaturTyp(new RisSearchParameterCaseLaw.JudikaturTyp(false, true))
                        .build()
        );



        if (results.getJudikaturResults().size() > 1) {
            throw new RuntimeException("More than one caselaw found for " + ecli);
        }

        RisJudikaturResult result = results.getJudikaturResults().getFirst();

        //maybe download HTML
        String fullHtml = fileHandlingService.loadFile(ecli, ".full.html");
        if (fullHtml == null) {
            fullHtml = htmlDownloadService.downloadHtml(result.getHtmlDocumentUrl());
            fileHandlingService.saveFile(result.getJudikaturMetadaten().getEcli(),".full.html",fullHtml);
        }

        //get "clean" html
        String cleanHtml = caselawTextService.prepareRISCaseLawHtml(fullHtml);

        //get text and sentences, if possible
        String textOnly = null;
        List<String> sentences = null;
        String sentencesFile = null;
        try {
            textOnly = fileHandlingService.loadFile(ecli, ".text.txt");
            if (textOnly == null) {
                textOnly = shrinkwrapPythonRestService.getTextFromHtml(cleanHtml);
                fileHandlingService.saveFile(ecli,".text.txt", textOnly);
            }

            sentencesFile = fileHandlingService.loadFile(ecli, ".sentences.txt");
            sentences = new ArrayList<>();
            if (sentencesFile == null) {
                sentences = shrinkwrapPythonRestService.getSentencesFromCaseLaw(textOnly);
                sentencesFile = String.join("\n", sentences);
                fileHandlingService.saveFile(ecli,".sentences.txt", sentencesFile);
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        //maybe sentences and text-only
        CaseLawDataset dataset = new CaseLawDataset(
                result.getMetadaten().getId(),
                result.getMetadaten().getApplicationType().value(),
                result.getMetadaten().getOrgan(),
                result.getMetadaten().getPublished(),
                result.getMetadaten().getChanged(),
                result.getMetadaten().getUrl(),
                result.getHtmlDocumentUrl(),
                String.join(";", result.getJudikaturMetadaten().getGeschaeftszahl()),
                result.getJudikaturMetadaten().getEcli(),
                null,
                null,
                null,
                cleanHtml,
                sentencesFile);

        return dataset;
    }


    @Override
    public CaseLawEntity importJudikaturResult(RisJudikaturResult result) {
        String docNumber = result.getMetadaten().getId();
        Optional<CaseLawEntity> dbEntity = caseLawRepository.findCaseLawEntityByDocNumber(docNumber);
        CaseLawEntity entity;
        if (dbEntity.isPresent()) {
            entity = dbEntity.get();
        } else {
            entity = mapJudikaturResultToEntity(result);
            entity = caseLawRepository.save(entity);
        }

        //check if html exists, otherwise download
        boolean textMayExist = true;
        if (Strings.isEmpty(entity.getFullCleanHtml())) {
            String htmlContent = htmlDownloadService.downloadHtml(entity.getHtmlUrl());
            String cleanHtml = caselawTextService.prepareRISCaseLawHtml(htmlContent);
            entity.setFullCleanHtml(cleanHtml);
            textMayExist = false;
        }

        //check if text entity exists, otherwise create
        if (textMayExist) {
            Optional<CaseLawAnalysisEntity> textEntity = caseLawAnalysisRepository.findFirstByAnalysisTypeAndCaseLaw_IdOrderByAnalysisVersionDesc("text", entity.getId());
            if (textEntity.isEmpty()) {
                textMayExist = false;
            }
        }
        if (!textMayExist) {
            CaseLawAnalysisEntity analysisEntity = createTextConversion(entity);

            //try to find identical entries, if any
            if (analysisEntity.getSentenceHash() != null) {
                Optional<CaseLawAnalysisEntity> identical = caseLawAnalysisRepository.findFirstBySentenceHashAndIdenticalToIsNull(analysisEntity.getSentenceHash());
                if (identical.isPresent()) {
                    analysisEntity.setIdenticalTo(identical.get().getCaseLaw());
                }
            }

            entity = caseLawRepository.save(entity);
            analysisEntity = caseLawAnalysisRepository.save(analysisEntity);
        }
        return entity;
    }

    /** The analysis_subtype a summary of this decision is stored with. */
    public static String summarySubType(CaseLawEntity caseLawEntity) {
        String applicationType = caseLawEntity.getApplicationType();
        if (applicationType.equalsIgnoreCase(RisCourt.VfGH.toString())) {
            return "vfghCase";
        } else if (applicationType.equalsIgnoreCase(RisCourt.VwGH.toString())) {
            return "vwghCase";
        } else if (applicationType.equalsIgnoreCase(RisCourt.BVwG.toString())) {
            return "bvwgCase";
        } else if (applicationType.equalsIgnoreCase(RisCourt.LVwG.toString())) {
            return "lvwgCase";
        } else if (applicationType.equalsIgnoreCase(RisCourt.DSB.toString()) || applicationType.equalsIgnoreCase("dsk")) {
            return "dsbCase";
        }
        return "civilCase";
    }

    public static CaseLawAnalysisEntity createTextConversion(CaseLawEntity entity) {
        String fullTextOnly = PandocTextWrapper.convertHtmlToText(entity.getFullCleanHtml());
        long wordCount = fullTextOnly.split(" ").length;

        List<SentenceHashingTools.HashedSentence> sentenceModel = SentenceHashingTools.getSentenceModel(fullTextOnly);
        String sentenceHash = SentenceHashingTools.getHashFromModel(sentenceModel);

        CaseLawAnalysisEntity analysisEntity = new CaseLawAnalysisEntity();
        analysisEntity.setWordCount(wordCount);
        analysisEntity.setCaseLaw(entity);
        analysisEntity.setFullText(fullTextOnly);
        analysisEntity.setSentenceHash(sentenceHash);
        analysisEntity.setAnalysisVersion(2);
        return analysisEntity;
    }

    @Deprecated
    @Override
    public void createSentenceHashForExistingEntries() {
        Pageable pageable = PageRequest.of(0, 100);
        Page<CaseLawAnalysisEntity> page;
        do {
            page = caseLawAnalysisRepository.findAllBySentenceHashIsNullAndAnalysisType("text", pageable);
            for (CaseLawAnalysisEntity analysisEntity : page.getContent()) {
                String fullText = analysisEntity.getFullText();
                List<SentenceHashingTools.HashedSentence> sentenceModel = SentenceHashingTools.getSentenceModel(fullText);
                String sentenceHash = SentenceHashingTools.getHashFromModel(sentenceModel);
                analysisEntity.setSentenceHash(sentenceHash);
                caseLawAnalysisRepository.save(analysisEntity);

            }
            pageable = page.nextPageable();
            log.info("Processed " + page.getTotalElements() + " entries");
        } while (!page.isLast());
    }

    @Deprecated
    @Override
    public void regenerateTextConversion(boolean missingOnly) {
        Pageable pageable = PageRequest.of(0, 100);
        Page<CaseLawEntity> page;
        do {
            if (missingOnly) {
                page = caseLawRepository.findCaseLawWithoutAnalysis(pageable);
            }
            else {
                page = caseLawRepository.findAll(pageable);
            }
            for (CaseLawEntity entity : page.getContent()) {
                Optional<CaseLawAnalysisEntity> textEntity = caseLawAnalysisRepository.findFirstByAnalysisTypeAndCaseLaw_IdOrderByAnalysisVersionDesc("text", entity.getId());
                if (!textEntity.isPresent()) {
                    if (!Strings.isEmpty(entity.getFullCleanHtml())) {
                        CaseLawAnalysisEntity analysisEntity = createTextConversion(entity);

                        //try to find identical entries, if any
                        if (analysisEntity.getSentenceHash() != null) {
                            Optional<CaseLawAnalysisEntity> identical = caseLawAnalysisRepository.findFirstBySentenceHashAndIdenticalToIsNull(analysisEntity.getSentenceHash());
                            if (identical.isPresent()) {
                                analysisEntity.setIdenticalTo(identical.get().getCaseLaw());
                            }
                        }

                        analysisEntity = caseLawAnalysisRepository.save(analysisEntity);
                    }
                }

            }
            pageable = page.nextPageable();
            log.info(page.getNumber() + " / " + page.getTotalPages() + " pages");
        } while (!page.isLast());
    }
}
