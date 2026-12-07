package com.taskpilot.ai.service;

import com.taskpilot.ai.config.AiModelConfig;
import com.taskpilot.ai.gatekeeper.GatekeeperService;
import com.taskpilot.ai.routing.CandidateChainBuilder;
import com.taskpilot.ai.routing.CopilotRoutingProperties;
import com.taskpilot.ai.routing.ModelCandidate;
import com.taskpilot.ai.util.TokenEstimationUtil;
import dev.langchain4j.model.chat.StreamingChatModel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import jakarta.annotation.Nullable;
import org.springframework.stereotype.Service;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Slf4j
@Service
public class SmartRoutingService {

    // Quality-first primary, then responsiveness-first Gemini fallbacks.
    private final StreamingChatModel geminiPrimaryModel;
    private final StreamingChatModel geminiFallback1Model;
    private final StreamingChatModel geminiFallback2Model;
    private final StreamingChatModel geminiFallback3Model;
    private final StreamingChatModel geminiFallback4Model;
    private final StreamingChatModel geminiFallback5Model;
    private final StreamingChatModel geminiFallback6Model;
    private final StreamingChatModel geminiFallback7Model;

    private final StreamingChatModel groqOssReasoningModel;
    private final StreamingChatModel groqOssReasoningFallback1Model;
    private final StreamingChatModel openRouterReasoningModel;
    private final StreamingChatModel openRouterReasoningFallback1Model;
    private final StreamingChatModel openRouterReasoningFallback2Model;
    private final StreamingChatModel openRouterReasoningFallback3Model;
    private final StreamingChatModel openRouterReasoningFallback4Model;
    private final StreamingChatModel openRouterReasoningFallback5Model;
    private final StreamingChatModel openRouterReasoningFallback6Model;
    private final StreamingChatModel openRouterReasoningFallback7Model;
    private final StreamingChatModel openRouterReasoningFallback8Model;
    private final StreamingChatModel openRouterReasoningFallback9Model;
    private final StreamingChatModel openRouterReasoningFallback10Model;

    private final StreamingChatModel groqOssReasoningTextModel;
    private final StreamingChatModel groqOssReasoningFallback1TextModel;
    private final StreamingChatModel openRouterReasoningTextModel;

    private final TokenEstimationUtil tokenEstimationUtil;
    private final GatekeeperService gatekeeperService;
    private final com.taskpilot.contracts.assignment.port.out.SystemSettingPort systemSettingPort;
    private final AiModelConfig aiModelConfig;
    private final CopilotRoutingProperties copilotRoutingProperties;
    private final CandidateChainBuilder candidateChainBuilder;

    @Value("${ai.gemini.model-name:gemini-3.5-flash}")
    private String geminiModelName;

    @Value("${ai.gemini.fallback1-model:gemini-2.5-flash}")
    private String geminiFallback1ModelName;

    @Value("${ai.gemini.fallback2-model:gemini-3.1-flash-lite}")
    private String geminiFallback2ModelName;

    @Value("${ai.gemini.fallback3-model:gemini-2.5-flash-lite}")
    private String geminiFallback3ModelName;

    @Value("${ai.gemini.fallback4-model:gemini-2.5-pro}")
    private String geminiFallback4ModelName;

    @Value("${ai.gemini.fallback5-model:gemini-3.5-flash-lite}")
    private String geminiFallback5ModelName;

    @Value("${ai.gemini.fallback6-model:gemini-3.8-flash}")
    private String geminiFallback6ModelName;

    @Value("${ai.gemini.fallback7-model:gemini-3.1-pro-preview}")
    private String geminiFallback7ModelName;

    @Value("${ai.gemini.waterfall-max-attempts:4}")
    private int geminiWaterfallMaxAttempts;

    @Value("${ai.gemini.use-for-tools:true}")
    private boolean useGeminiForTools = true;

    @Value("${ai.groq.reasoning-model:openai/gpt-oss-120b}")
    private String groqReasoningModelName;

    @Value("${ai.groq.reasoning-fallback1-model:openai/gpt-oss-20b}")
    private String groqReasoningFallback1ModelName;

    @Value("${ai.groq.enabled:false}")
    private boolean groqEnabled;

    @Value("${ai.openrouter.reasoning-model:}")
    private String openRouterReasoningModelName;

    @Value("${ai.openrouter.reasoning-fallback1-model:}")
    private String openRouterReasoningFallback1ModelName;

    @Value("${ai.openrouter.reasoning-fallback2-model:}")
    private String openRouterReasoningFallback2ModelName;

    @Value("${ai.openrouter.reasoning-fallback3-model:}")
    private String openRouterReasoningFallback3ModelName;

    @Value("${ai.openrouter.reasoning-fallback4-model:}")
    private String openRouterReasoningFallback4ModelName;

    @Value("${ai.openrouter.reasoning-fallback5-model:}")
    private String openRouterReasoningFallback5ModelName;

    @Value("${ai.openrouter.reasoning-fallback6-model:}")
    private String openRouterReasoningFallback6ModelName;

    @Value("${ai.openrouter.reasoning-fallback7-model:}")
    private String openRouterReasoningFallback7ModelName;

    @Value("${ai.openrouter.reasoning-fallback8-model:}")
    private String openRouterReasoningFallback8ModelName;

    @Value("${ai.openrouter.reasoning-fallback9-model:}")
    private String openRouterReasoningFallback9ModelName;

    @Value("${ai.openrouter.reasoning-fallback10-model:}")
    private String openRouterReasoningFallback10ModelName;

    @Value("${ai.openrouter.enabled:false}")
    private boolean openRouterEnabled;

    @Value("${ai.openrouter.allow-paid-models:false}")
    private boolean openRouterAllowPaidModels;

    @Value("${ai.routing.token-threshold:8000}")
    private int tokenThreshold;

    @Value("${ai.routing.gatekeeper-enabled:false}")
    private boolean gatekeeperEnabled = false;

    @Value("${ai.routing.tool-keywords:project,task,sprint,comment,member,role,status,project status,workload,assign,candidates,task list,project progress,my projects,project list,unassigned,not assigned,notification,unread,confirm,confirm_action,apply,xac nhan,dong y,thuc hien,du an,liet ke project,liet ke du an,chua phan cong,chua duoc phan cong,task chua gan,giao viec,tinh trang,tien do,danh sach task,cong viec,ung vien,giao task,gan task,chia viec,tao task,tao cong viec,bình luận,binh luan,comment cua toi,thong bao,thông báo,chua doc,chưa đọc,skill,ky nang,kỹ năng,tai lieu,tài liệu,document,docs,knowledge,rag,kien thuc,kiến thức,quy dinh,quy định,chinh sach,chính sách,huong dan,hướng dẫn,file,tep,tệp,tai file,tải file,download,link file,dinh kem,đính kèm,chat,tin nhan,tin nhắn,hoi thoai,hội thoại,nhom chat,nhóm chat,channel,kenh,kênh,announcement,hop,họp,cuoc hop,cuộc họp,lich hop,lịch họp,meeting,bien ban,biên bản,action item,tom tat hop,tóm tắt họp}")
    private String toolKeywordsRaw;

    @Value("${ai.routing.ahp-fallback-keywords:phan cong,giao viec,chia viec,chon ai,chon nguoi,tim nguoi,ai ranh,ung vien,assign,candidate,workload,chia task}")
    private String ahpFallbackKeywordsRaw;

    public SmartRoutingService(
            @Qualifier("geminiFlashModel") StreamingChatModel geminiPrimaryModel,
            @Qualifier("geminiFallback1Model") StreamingChatModel geminiFallback1Model,
            @Qualifier("geminiFallback2Model") StreamingChatModel geminiFallback2Model,
            @Qualifier("geminiFallback3Model") StreamingChatModel geminiFallback3Model,
            @Qualifier("geminiFallback4Model") StreamingChatModel geminiFallback4Model,
            @Qualifier("geminiFallback5Model") StreamingChatModel geminiFallback5Model,
            @Qualifier("geminiFallback6Model") StreamingChatModel geminiFallback6Model,
            @Qualifier("geminiFallback7Model") StreamingChatModel geminiFallback7Model,
            @Qualifier("groqOssReasoningModel") @Nullable StreamingChatModel groqOssReasoningModel,
            @Qualifier("groqOssReasoningFallback1Model") @Nullable StreamingChatModel groqOssReasoningFallback1Model,
            @Qualifier("openRouterReasoningModel") @Nullable StreamingChatModel openRouterReasoningModel,
            @Qualifier("openRouterReasoningFallback1Model") @Nullable StreamingChatModel openRouterReasoningFallback1Model,
            @Qualifier("openRouterReasoningFallback2Model") @Nullable StreamingChatModel openRouterReasoningFallback2Model,
            @Qualifier("openRouterReasoningFallback3Model") @Nullable StreamingChatModel openRouterReasoningFallback3Model,
            @Qualifier("openRouterReasoningFallback4Model") @Nullable StreamingChatModel openRouterReasoningFallback4Model,
            @Qualifier("openRouterReasoningFallback5Model") @Nullable StreamingChatModel openRouterReasoningFallback5Model,
            @Qualifier("openRouterReasoningFallback6Model") @Nullable StreamingChatModel openRouterReasoningFallback6Model,
            @Qualifier("openRouterReasoningFallback7Model") @Nullable StreamingChatModel openRouterReasoningFallback7Model,
            @Qualifier("openRouterReasoningFallback8Model") @Nullable StreamingChatModel openRouterReasoningFallback8Model,
            @Qualifier("openRouterReasoningFallback9Model") @Nullable StreamingChatModel openRouterReasoningFallback9Model,
            @Qualifier("openRouterReasoningFallback10Model") @Nullable StreamingChatModel openRouterReasoningFallback10Model,
            @Qualifier("groqOssReasoningTextModel") @Nullable StreamingChatModel groqOssReasoningTextModel,
            @Qualifier("groqOssReasoningFallback1TextModel") @Nullable StreamingChatModel groqOssReasoningFallback1TextModel,
            @Qualifier("openRouterReasoningTextModel") @Nullable StreamingChatModel openRouterReasoningTextModel,
            TokenEstimationUtil tokenEstimationUtil,
            GatekeeperService gatekeeperService,
            com.taskpilot.contracts.assignment.port.out.SystemSettingPort systemSettingPort,
            AiModelConfig aiModelConfig) {
        this(
                geminiPrimaryModel, geminiFallback1Model, geminiFallback2Model, geminiFallback3Model,
                geminiFallback4Model, geminiFallback5Model, geminiFallback6Model, geminiFallback7Model,
                groqOssReasoningModel, groqOssReasoningFallback1Model,
                openRouterReasoningModel, openRouterReasoningFallback1Model, openRouterReasoningFallback2Model,
                openRouterReasoningFallback3Model, openRouterReasoningFallback4Model, openRouterReasoningFallback5Model,
                openRouterReasoningFallback6Model, openRouterReasoningFallback7Model, openRouterReasoningFallback8Model,
                openRouterReasoningFallback9Model, openRouterReasoningFallback10Model,
                groqOssReasoningTextModel, groqOssReasoningFallback1TextModel, openRouterReasoningTextModel,
                tokenEstimationUtil, gatekeeperService, systemSettingPort, aiModelConfig,
                new CopilotRoutingProperties());
    }

    @Autowired
    public SmartRoutingService(
            @Qualifier("geminiFlashModel") StreamingChatModel geminiPrimaryModel,
            @Qualifier("geminiFallback1Model") StreamingChatModel geminiFallback1Model,
            @Qualifier("geminiFallback2Model") StreamingChatModel geminiFallback2Model,
            @Qualifier("geminiFallback3Model") StreamingChatModel geminiFallback3Model,
            @Qualifier("geminiFallback4Model") StreamingChatModel geminiFallback4Model,
            @Qualifier("geminiFallback5Model") StreamingChatModel geminiFallback5Model,
            @Qualifier("geminiFallback6Model") StreamingChatModel geminiFallback6Model,
            @Qualifier("geminiFallback7Model") StreamingChatModel geminiFallback7Model,
            @Qualifier("groqOssReasoningModel") @Nullable StreamingChatModel groqOssReasoningModel,
            @Qualifier("groqOssReasoningFallback1Model") @Nullable StreamingChatModel groqOssReasoningFallback1Model,
            @Qualifier("openRouterReasoningModel") @Nullable StreamingChatModel openRouterReasoningModel,
            @Qualifier("openRouterReasoningFallback1Model") @Nullable StreamingChatModel openRouterReasoningFallback1Model,
            @Qualifier("openRouterReasoningFallback2Model") @Nullable StreamingChatModel openRouterReasoningFallback2Model,
            @Qualifier("openRouterReasoningFallback3Model") @Nullable StreamingChatModel openRouterReasoningFallback3Model,
            @Qualifier("openRouterReasoningFallback4Model") @Nullable StreamingChatModel openRouterReasoningFallback4Model,
            @Qualifier("openRouterReasoningFallback5Model") @Nullable StreamingChatModel openRouterReasoningFallback5Model,
            @Qualifier("openRouterReasoningFallback6Model") @Nullable StreamingChatModel openRouterReasoningFallback6Model,
            @Qualifier("openRouterReasoningFallback7Model") @Nullable StreamingChatModel openRouterReasoningFallback7Model,
            @Qualifier("openRouterReasoningFallback8Model") @Nullable StreamingChatModel openRouterReasoningFallback8Model,
            @Qualifier("openRouterReasoningFallback9Model") @Nullable StreamingChatModel openRouterReasoningFallback9Model,
            @Qualifier("openRouterReasoningFallback10Model") @Nullable StreamingChatModel openRouterReasoningFallback10Model,
            @Qualifier("groqOssReasoningTextModel") @Nullable StreamingChatModel groqOssReasoningTextModel,
            @Qualifier("groqOssReasoningFallback1TextModel") @Nullable StreamingChatModel groqOssReasoningFallback1TextModel,
            @Qualifier("openRouterReasoningTextModel") @Nullable StreamingChatModel openRouterReasoningTextModel,
            TokenEstimationUtil tokenEstimationUtil,
            GatekeeperService gatekeeperService,
            com.taskpilot.contracts.assignment.port.out.SystemSettingPort systemSettingPort,
            AiModelConfig aiModelConfig,
            @Nullable CopilotRoutingProperties copilotRoutingProperties) {
        this.geminiPrimaryModel = geminiPrimaryModel;
        this.geminiFallback1Model = geminiFallback1Model;
        this.geminiFallback2Model = geminiFallback2Model;
        this.geminiFallback3Model = geminiFallback3Model;
        this.geminiFallback4Model = geminiFallback4Model;
        this.geminiFallback5Model = geminiFallback5Model;
        this.geminiFallback6Model = geminiFallback6Model;
        this.geminiFallback7Model = geminiFallback7Model;
        this.groqOssReasoningModel = groqOssReasoningModel;
        this.groqOssReasoningFallback1Model = groqOssReasoningFallback1Model;
        this.openRouterReasoningModel = openRouterReasoningModel;
        this.openRouterReasoningFallback1Model = openRouterReasoningFallback1Model;
        this.openRouterReasoningFallback2Model = openRouterReasoningFallback2Model;
        this.openRouterReasoningFallback3Model = openRouterReasoningFallback3Model;
        this.openRouterReasoningFallback4Model = openRouterReasoningFallback4Model;
        this.openRouterReasoningFallback5Model = openRouterReasoningFallback5Model;
        this.openRouterReasoningFallback6Model = openRouterReasoningFallback6Model;
        this.openRouterReasoningFallback7Model = openRouterReasoningFallback7Model;
        this.openRouterReasoningFallback8Model = openRouterReasoningFallback8Model;
        this.openRouterReasoningFallback9Model = openRouterReasoningFallback9Model;
        this.openRouterReasoningFallback10Model = openRouterReasoningFallback10Model;
        this.groqOssReasoningTextModel = groqOssReasoningTextModel;
        this.groqOssReasoningFallback1TextModel = groqOssReasoningFallback1TextModel;
        this.openRouterReasoningTextModel = openRouterReasoningTextModel;
        this.tokenEstimationUtil = tokenEstimationUtil;
        this.gatekeeperService = gatekeeperService;
        this.systemSettingPort = systemSettingPort;
        this.aiModelConfig = aiModelConfig;
        this.copilotRoutingProperties = copilotRoutingProperties != null ? copilotRoutingProperties : new CopilotRoutingProperties();
        this.candidateChainBuilder = new CandidateChainBuilder(systemSettingPort, aiModelConfig, this.copilotRoutingProperties);
    }

    public record RoutingDecision(
            StreamingChatModel model,
            String modelName,
            boolean requiresAHP,
            boolean requiresTools,
            List<ModelCandidate> chain) {
        public RoutingDecision(StreamingChatModel model, String modelName, boolean requiresAHP, boolean requiresTools) {
            this(model, modelName, requiresAHP, requiresTools, List.of());
        }
    }

    public List<ModelCandidate> candidateChain(boolean requiresTools) {
        return candidateChainBuilder.build(requiresTools, buildProviderSlots());
    }

    public int maxModelAttempts(List<ModelCandidate> chain) {
        return candidateChainBuilder.maxModelAttempts(chain);
    }

    public int turnDeadlineSeconds() {
        return candidateChainBuilder.deadlineSeconds();
    }

    public StreamingChatModel resolveCandidateModel(ModelCandidate candidate, String type) {
        if (candidate == null) {
            return null;
        }
        String effectiveType = (type == null || type.isBlank()) ? "reasoning" : type;
        return getModelByProviderAndName(candidate.provider(), candidate.model(), effectiveType);
    }

    private CandidateChainBuilder.ProviderSlots buildProviderSlots() {
        List<String> geminiModels = new ArrayList<>();
        addIfPresent(geminiModels, geminiModelName);
        addIfPresent(geminiModels, geminiFallback1ModelName);
        addIfPresent(geminiModels, geminiFallback2ModelName);
        addIfPresent(geminiModels, geminiFallback3ModelName);
        addIfPresent(geminiModels, geminiFallback4ModelName);
        addIfPresent(geminiModels, geminiFallback5ModelName);
        addIfPresent(geminiModels, geminiFallback6ModelName);
        addIfPresent(geminiModels, geminiFallback7ModelName);

        List<String> openRouterModels = new ArrayList<>();
        addIfPresent(openRouterModels, openRouterReasoningModelName);
        addIfPresent(openRouterModels, openRouterReasoningFallback1ModelName);
        addIfPresent(openRouterModels, openRouterReasoningFallback2ModelName);
        addIfPresent(openRouterModels, openRouterReasoningFallback3ModelName);
        addIfPresent(openRouterModels, openRouterReasoningFallback4ModelName);
        addIfPresent(openRouterModels, openRouterReasoningFallback5ModelName);
        addIfPresent(openRouterModels, openRouterReasoningFallback6ModelName);
        addIfPresent(openRouterModels, openRouterReasoningFallback7ModelName);
        addIfPresent(openRouterModels, openRouterReasoningFallback8ModelName);
        addIfPresent(openRouterModels, openRouterReasoningFallback9ModelName);
        addIfPresent(openRouterModels, openRouterReasoningFallback10ModelName);

        return new CandidateChainBuilder.ProviderSlots(
                groqEnabled,
                groqReasoningModelName,
                useGeminiForTools,
                geminiModels,
                openRouterEnabled,
                openRouterAllowPaidModels,
                openRouterModels);
    }

    private static void addIfPresent(List<String> list, String value) {
        if (value != null && !value.isBlank()) {
            list.add(value.trim());
        }
    }

    public RoutingDecision route(String userMessage) {
        return route(userMessage, null);
    }

    public RoutingDecision route(String userMessage, String contextHistory) {
        String normalized = normalize(userMessage);
        String normalizedContext = normalize(contextHistory);
        boolean directAssignmentExecution = isDirectAssignmentExecution(normalized, normalizedContext);
        boolean pendingActionConfirmation = isPendingActionConfirmation(userMessage, normalized);
        boolean requiresAHP = directAssignmentExecution || pendingActionConfirmation ? false : resolveRequiresAHP(userMessage);

        int estimatedTokens = tokenEstimationUtil.estimateTotal(userMessage, contextHistory);
        log.info("[SmartRouting] Route requested. groqEnabled={}, groqOssReasoningModel={}, groqOssReasoningTextModel={}, openRouterEnabled={}, requiresAHP={}, tokens: {}",
                groqEnabled,
                groqOssReasoningModel != null ? "non-null" : "null",
                groqOssReasoningTextModel != null ? "non-null" : "null",
                openRouterEnabled,
                requiresAHP,
                estimatedTokens);

        boolean hasExecutionVerb = containsAny(normalized, List.of(
            "tao", "them", "sua", "xoa", "cap nhat", "doi", "gan", "giao", "assign", "move", "close", "complete", "start", "delete", "update", "create", "recommend", "goi y"
        ));

        boolean likelyNeedsTools = pendingActionConfirmation || directAssignmentExecution || hasExecutionVerb
                || detectScopes(userMessage).contains(ToolScope.KNOWLEDGE)
                || containsAny(normalized, splitKeywords(toolKeywordsRaw));
        boolean heavyContext = estimatedTokens > tokenThreshold;

        boolean branchRequiresTools;
        String tierLabel;
        if (requiresAHP) {
            branchRequiresTools = true;
            tierLabel = "REASONING";
        } else if (heavyContext) {
            branchRequiresTools = likelyNeedsTools;
            tierLabel = "REASONING";
        } else if (likelyNeedsTools) {
            branchRequiresTools = true;
            tierLabel = "TOOL-FRIENDLY";
        } else {
            branchRequiresTools = false;
            tierLabel = "LIGHT";
        }

        List<ModelCandidate> chain = candidateChain(branchRequiresTools);
        if (chain.isEmpty()) {
            log.warn("[SmartRouting] Routing to {} tier but candidate chain is empty (requiresAHP={}, requiresTools={}, tokens={})",
                    tierLabel, requiresAHP, branchRequiresTools, estimatedTokens);
            return new RoutingDecision(null, "none", requiresAHP, branchRequiresTools, List.of());
        }

        ModelCandidate first = chain.get(0);
        StreamingChatModel selectedModel = resolveCandidateModel(first, "reasoning");
        String selectedName = selectedModel != null ? getModelName(selectedModel) : first.model();
        log.info("[SmartRouting] Routing to {} model ({} / {}) - requiresAHP={}, requiresTools={}, tokens={}",
                tierLabel, first.provider(), selectedName, requiresAHP, branchRequiresTools, estimatedTokens);
        return new RoutingDecision(selectedModel, selectedName, requiresAHP, branchRequiresTools, chain);
    }

    public Set<ToolScope> detectScopes(String message) {
        Set<ToolScope> scopes = EnumSet.noneOf(ToolScope.class);
        String normalized = normalize(message);
        
        if (containsAny(normalized, List.of("task", "cong viec", "cong việc", "tao task", "tao cong viec", "status", "nhiem vu"))) scopes.add(ToolScope.TASK);
        if (containsAny(normalized, List.of("sprint", "chu ky"))) scopes.add(ToolScope.SPRINT);
        if (containsAny(normalized, List.of("project", "du an"))) scopes.add(ToolScope.PROJECT);
        if (containsAny(normalized, List.of("giao", "assign", "phan cong", "phu hop", "ai lam", "member", "thanh vien", "recommend", "goi y", "skill", "ky nang", "kỹ năng", "level", "profile", "ho so"))) {
            scopes.add(ToolScope.ASSIGNMENT);
            scopes.add(ToolScope.AHP);
            scopes.add(ToolScope.MEMBER);
        }
        if (containsAny(normalized, List.of("comment", "binh luan", "binh luận", "comment cua toi", "comment cua minh"))) scopes.add(ToolScope.COMMENT);
        if (containsAny(normalized, List.of("notification", "unread", "thong bao", "thông báo", "chua doc", "chưa đọc"))) scopes.add(ToolScope.NOTIFICATION);
        if (containsAny(normalized, List.of("tai lieu", "document", "docs", "knowledge", "rag", "kien thuc", "quy dinh", "chinh sach", "huong dan", "huongdan", "quydinh", "tailieu", "de cuong", "outline", "proposal"))) scopes.add(ToolScope.KNOWLEDGE);
        if (containsAny(normalized, List.of("file", "tep", "tai file", "download", "link file", "dinh kem", "pdf", "docx", "xlsx", "png", "jpg", "anh", "dung luong", "kich thuoc"))) scopes.add(ToolScope.FILE);
        if (containsAny(normalized, List.of("chat", "tin nhan", "hoi thoai", "nhom chat", "channel", "kenh", "announcement"))) scopes.add(ToolScope.CHAT);
        if (containsAny(normalized, List.of("hop", "cuoc hop", "lich hop", "meeting", "meet", "hen gio", "bien ban", "action item", "tom tat hop"))) scopes.add(ToolScope.MEETING);
        
        return scopes.isEmpty() ? EnumSet.of(ToolScope.GENERAL) : scopes;
    }

    private boolean isDirectAssignmentExecution(String normalized, String normalizedContext) {
        if (normalized == null || normalized.isBlank()) {
            return false;
        }

        String combined = normalized + "\n" + (normalizedContext == null ? "" : normalizedContext);
        boolean hasAssignmentIntent = containsAny(combined, List.of(
                "phan cong", "giao task", "giao viec", "gan task", "gan viec", "gan luon",
                "chia viec", "assign", "assignment", "assignee", "intent: assign_task"));
        boolean hasExecutionIntent = containsAny(normalized, List.of(
                "thuc hien", "tien hanh", "ap dung", "lam di", "cap nhat", "xong gan",
                "gan luon", "assign it", "immediately", "execute", "apply", "do it"));
        boolean hasConcreteTask = normalized.matches("(?s).*\\btask\\s*\\d+\\b.*")
                || normalized.matches("(?s).*\\btaskid\\s*[:#]?\\s*\\d+\\b.*")
                || normalized.matches("(?s).*intent:\\s*assign_task_\\d+.*");
        boolean hasSpecificTarget = normalized.matches("(?s).*\\b(cho|to)\\s+[a-z0-9_]+\\b.*");

        return hasAssignmentIntent && (hasExecutionIntent || hasConcreteTask || hasSpecificTarget);
    }

    private boolean isPendingActionConfirmation(String userMessage, String normalized) {
        if (userMessage == null || userMessage.isBlank()) {
            return false;
        }
        boolean hasUuid = userMessage.matches(".*\\b[a-f0-9-]{24,}\\b.*");
        return normalized.contains("confirm_action")
                || (hasUuid && containsAny(normalized, List.of(
                        "confirm", "confirmed", "xac nhan", "dong y", "thuc hien", "apply")));
    }

    /**
     * Quality-first, then response-first. By default, only the primary and two
     * fast Gemini fallbacks are attempted before switching to the external model.
     */
    public StreamingChatModel getNextStreamingFallback(StreamingChatModel currentModel) {
        return getNextStreamingFallbackInternal(currentModel);
    }

    private StreamingChatModel getNextStreamingFallbackInternal(StreamingChatModel currentModel) {
        if (currentModel == null) {
            return null;
        }
        String currentType = getModelType(currentModel);
        String targetType = ("text".equalsIgnoreCase(currentType) || currentType.endsWith("text")) ? "text" : "reasoning";
        boolean requiresTools = !"text".equals(targetType);

        List<ModelCandidate> chain = candidateChain(requiresTools);
        if (chain.isEmpty()) {
            return currentModel;
        }

        String currentProvider = getModelProvider(currentModel);
        String currentModelName = getModelName(currentModel);
        String currentIdentity = ModelCandidate.identityOf(currentProvider, currentModelName);

        int currentIndex = -1;
        if (!"UNKNOWN".equalsIgnoreCase(currentProvider) && !"Unknown".equalsIgnoreCase(currentModelName)) {
            for (int i = 0; i < chain.size(); i++) {
                if (chain.get(i).identity().equals(currentIdentity)) {
                    currentIndex = i;
                    break;
                }
            }
        }

        int start = currentIndex >= 0 ? currentIndex + 1 : 0;
        for (int i = start; i < chain.size(); i++) {
            ModelCandidate candidate = chain.get(i);
            if (candidate.identity().equals(currentIdentity)) {
                continue;
            }
            StreamingChatModel resolved = resolveCandidateModel(candidate, targetType);
            if (resolved != null && resolved != currentModel) {
                return resolved;
            }
        }
        return currentModel;
    }

    public boolean hasStreamingFallbackAfter(StreamingChatModel currentModel) {
        return getNextStreamingFallbackInternal(currentModel) != currentModel;
    }

    private StreamingChatModel getNextOpenRouterReasoningFallback(StreamingChatModel currentModel) {
        if (currentModel == openRouterReasoningTextModel) {
            return currentModel;
        }
        if (currentModel == openRouterReasoningModel) return firstAvailable(openRouterReasoningFallback1Model, currentModel);
        if (currentModel == openRouterReasoningFallback1Model) return firstAvailable(openRouterReasoningFallback2Model, currentModel);
        if (currentModel == openRouterReasoningFallback2Model) return firstAvailable(openRouterReasoningFallback3Model, currentModel);
        if (currentModel == openRouterReasoningFallback3Model) return firstAvailable(openRouterReasoningFallback4Model, currentModel);
        if (currentModel == openRouterReasoningFallback4Model) return firstAvailable(openRouterReasoningFallback5Model, currentModel);
        if (currentModel == openRouterReasoningFallback5Model) return firstAvailable(openRouterReasoningFallback6Model, currentModel);
        if (currentModel == openRouterReasoningFallback6Model) return firstAvailable(openRouterReasoningFallback7Model, currentModel);
        if (currentModel == openRouterReasoningFallback7Model) return firstAvailable(openRouterReasoningFallback8Model, currentModel);
        if (currentModel == openRouterReasoningFallback8Model) return firstAvailable(openRouterReasoningFallback9Model, currentModel);
        if (currentModel == openRouterReasoningFallback9Model) return firstAvailable(openRouterReasoningFallback10Model, currentModel);
        if (currentModel == openRouterReasoningFallback10Model) {
            return currentModel;
        }
        return currentModel;
    }

    private StreamingChatModel firstAvailable(@Nullable StreamingChatModel preferred, StreamingChatModel fallback) {
        return preferred != null ? preferred : fallback;
    }

    private StreamingChatModel getOpenRouterEntryModel(StreamingChatModel fallbackWhenUnavailable) {
        if (openRouterEnabled && openRouterReasoningModel != null) {
            return openRouterReasoningModel;
        }
        return fallbackWhenUnavailable;
    }

    public StreamingChatModel getOpenRouterTextFallbackModel(StreamingChatModel currentModel) {
        if (openRouterEnabled && openRouterReasoningTextModel != null && currentModel != openRouterReasoningTextModel) {
            return openRouterReasoningTextModel;
        }
        return getFallbackTextModel();
    }

    public boolean isGeminiModel(StreamingChatModel model) {
        return "GEMINI".equalsIgnoreCase(getModelProvider(model));
    }

    public boolean supportsLargeContextAndTools(StreamingChatModel model) {
        return isGeminiModel(model)
                || isOpenRouterReasoningModel(model)
                || (groqEnabled && (model == groqOssReasoningModel || model == groqOssReasoningTextModel
                || model == groqOssReasoningFallback1Model || model == groqOssReasoningFallback1TextModel));
    }

    public boolean isOpenRouterReasoningModel(StreamingChatModel model) {
        return model == openRouterReasoningModel
                || model == openRouterReasoningTextModel
                || model == openRouterReasoningFallback1Model
                || model == openRouterReasoningFallback2Model
                || model == openRouterReasoningFallback3Model
                || model == openRouterReasoningFallback4Model
                || model == openRouterReasoningFallback5Model
                || model == openRouterReasoningFallback6Model
                || model == openRouterReasoningFallback7Model
                || model == openRouterReasoningFallback8Model
                || model == openRouterReasoningFallback9Model
                || model == openRouterReasoningFallback10Model;
    }

    public static boolean isRetiredModel(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return false;
        }
        String lower = modelName.trim().toLowerCase(Locale.ROOT);
        return lower.contains("llama-3.3")
                || lower.contains("llama-3.1-8b")
                || lower.contains("llama-4-scout")
                || lower.contains("gemini-2.0-flash")
                || lower.contains("gpt-4o")
                || lower.contains("deepseek-r1");
    }

    private StreamingChatModel resolveModelByPriority(String type) {
        try {
            java.util.Optional<java.util.Map<String, Object>> priorityRaw = systemSettingPort.findJsonObjectByKey("ai.model_priority");
            if (priorityRaw.isPresent() && !priorityRaw.get().isEmpty()) {
                Object modelsObj = priorityRaw.get().get("models");
                if (modelsObj instanceof List<?> list && !list.isEmpty()) {
                    for (int targetIndex = 0; targetIndex < list.size(); targetIndex++) {
                        Object item = list.get(targetIndex);
                        if (item instanceof java.util.Map<?, ?> map) {
                            String provider = map.containsKey("provider") ? String.valueOf(map.get("provider")).toUpperCase(Locale.ROOT) : "";
                            String modelName = map.containsKey("model") ? String.valueOf(map.get("model")) : "";
                            if (isRetiredModel(modelName)) {
                                log.warn("[SmartRouting] Skipping retired model from DB priority list: provider={}, model={}", provider, modelName);
                                continue;
                            }
                            StreamingChatModel resolved = getModelByProviderAndName(provider, modelName, type);
                            if (resolved != null) {
                                return resolved;
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[SmartRouting] Failed to resolve model from DB settings: {}", e.getMessage());
        }
        return null;
    }

    public StreamingChatModel getModelByProviderAndName(String provider, String modelName, String type) {
        if (modelName == null || modelName.isBlank() || isRetiredModel(modelName)) {
            if (isRetiredModel(modelName)) {
                log.warn("[SmartRouting] Refusing to resolve retired model: provider={}, model={}", provider, modelName);
            }
            return null;
        }
        StreamingChatModel dynamicModel = aiModelConfig.getOrCreateDynamicModel(provider, modelName, type);
        if (dynamicModel != null) {
            return dynamicModel;
        }
        if ("GEMINI".equals(provider)) {
            if (modelName.equals(geminiModelName)) return geminiPrimaryModel;
            if (modelName.equals(geminiFallback1ModelName)) return geminiFallback1Model;
            if (modelName.equals(geminiFallback2ModelName)) return geminiFallback2Model;
            if (modelName.equals(geminiFallback3ModelName)) return geminiFallback3Model;
            if (modelName.equals(geminiFallback4ModelName)) return geminiFallback4Model;
            if (modelName.equals(geminiFallback5ModelName)) return geminiFallback5Model;
            if (modelName.equals(geminiFallback6ModelName)) return geminiFallback6Model;
            if (modelName.equals(geminiFallback7ModelName)) return geminiFallback7Model;
            return geminiPrimaryModel;
        }
        if ("GROQ".equals(provider)) {
            if (modelName.equals(groqReasoningModelName)) {
                return ("text".equalsIgnoreCase(type) || type.endsWith("text")) ? groqOssReasoningTextModel : groqOssReasoningModel;
            }
            if (modelName.equals(groqReasoningFallback1ModelName)) {
                return ("text".equalsIgnoreCase(type) || type.endsWith("text")) ? groqOssReasoningFallback1TextModel : groqOssReasoningFallback1Model;
            }
            return ("text".equalsIgnoreCase(type) || type.endsWith("text")) ? groqOssReasoningTextModel : groqOssReasoningModel;
        }
        if ("OPENROUTER".equals(provider)) {
            if (modelName.equals(openRouterReasoningModelName)) {
                return ("text".equalsIgnoreCase(type) || type.endsWith("text")) ? openRouterReasoningTextModel : openRouterReasoningModel;
            }
            if (modelName.equals(openRouterReasoningFallback1ModelName)) return openRouterReasoningFallback1Model;
            if (modelName.equals(openRouterReasoningFallback2ModelName)) return openRouterReasoningFallback2Model;
            if (modelName.equals(openRouterReasoningFallback3ModelName)) return openRouterReasoningFallback3Model;
            if (modelName.equals(openRouterReasoningFallback4ModelName)) return openRouterReasoningFallback4Model;
            if (modelName.equals(openRouterReasoningFallback5ModelName)) return openRouterReasoningFallback5Model;
            if (modelName.equals(openRouterReasoningFallback6ModelName)) return openRouterReasoningFallback6Model;
            if (modelName.equals(openRouterReasoningFallback7ModelName)) return openRouterReasoningFallback7Model;
            if (modelName.equals(openRouterReasoningFallback8ModelName)) return openRouterReasoningFallback8Model;
            if (modelName.equals(openRouterReasoningFallback9ModelName)) return openRouterReasoningFallback9Model;
            if (modelName.equals(openRouterReasoningFallback10ModelName)) return openRouterReasoningFallback10Model;
            return ("text".equalsIgnoreCase(type) || type.endsWith("text")) ? openRouterReasoningTextModel : openRouterReasoningModel;
        }
        return null;
    }

    public StreamingChatModel getFallbackModel() {
        StreamingChatModel resolved = resolveModelByPriority("fallback");
        if (resolved != null) return resolved;
        if (openRouterEnabled && openRouterReasoningModel != null) {
            return openRouterReasoningModel;
        }
        if (groqEnabled && groqOssReasoningModel != null) {
            return groqOssReasoningModel;
        }
        return geminiPrimaryModel;
    }

    public StreamingChatModel getPrimaryModel() {
        StreamingChatModel resolved = resolveModelByPriority("primary");
        if (resolved != null) return resolved;
        return geminiPrimaryModel;
    }

    public StreamingChatModel getReasoningModel() {
        StreamingChatModel resolved = resolveModelByPriority("reasoning");
        if (resolved != null) return resolved;
        if (groqEnabled && groqOssReasoningModel != null) {
            return groqOssReasoningModel;
        }
        return geminiPrimaryModel;
    }

    public StreamingChatModel getReasoningTextModel() {
        StreamingChatModel resolved = resolveModelByPriority("reasoning_text");
        if (resolved != null) return resolved;
        if (groqEnabled && groqOssReasoningTextModel != null) {
            return groqOssReasoningTextModel;
        }
        return geminiPrimaryModel;
    }

    public StreamingChatModel getFallbackTextModel() {
        StreamingChatModel resolved = resolveModelByPriority("fallback_text");
        if (resolved != null) return resolved;
        if (openRouterEnabled && openRouterReasoningFallback1Model != null) {
            return openRouterReasoningFallback1Model;
        }
        if (groqEnabled && groqOssReasoningTextModel != null) {
            return groqOssReasoningTextModel;
        }
        return geminiPrimaryModel;
    }

    public StreamingChatModel getTextModel(String modelName) {
        if (modelName == null) {
            return getPrimaryModel();
        }
        if (modelName.equals(groqReasoningModelName)
                || modelName.equals(groqReasoningFallback1ModelName)
                || isOpenRouterReasoningModelName(modelName)) {
            return getReasoningTextModel();
        }
        return getPrimaryModel();
    }

    public String getModelName(StreamingChatModel model) {
        if (model == null) {
            return "Unknown";
        }
        String dynamicName = aiModelConfig.getModelName(model);
        if (dynamicName != null && !dynamicName.equals(model.getClass().getSimpleName())) {
            return dynamicName;
        }
        if (model == geminiPrimaryModel) return geminiModelName;
        if (model == geminiFallback1Model) return geminiFallback1ModelName;
        if (model == geminiFallback2Model) return geminiFallback2ModelName;
        if (model == geminiFallback3Model) return geminiFallback3ModelName;
        if (model == geminiFallback4Model) return geminiFallback4ModelName;
        if (model == geminiFallback5Model) return geminiFallback5ModelName;
        if (model == geminiFallback6Model) return geminiFallback6ModelName;
        if (model == geminiFallback7Model) return geminiFallback7ModelName;
        if (model == groqOssReasoningModel || model == groqOssReasoningTextModel) return groqReasoningModelName;
        if (model == groqOssReasoningFallback1Model || model == groqOssReasoningFallback1TextModel) return groqReasoningFallback1ModelName;
        if (model == openRouterReasoningModel || model == openRouterReasoningTextModel) return openRouterReasoningModelName;
        if (model == openRouterReasoningFallback1Model) return openRouterReasoningFallback1ModelName;
        if (model == openRouterReasoningFallback2Model) return openRouterReasoningFallback2ModelName;
        if (model == openRouterReasoningFallback3Model) return openRouterReasoningFallback3ModelName;
        if (model == openRouterReasoningFallback4Model) return openRouterReasoningFallback4ModelName;
        if (model == openRouterReasoningFallback5Model) return openRouterReasoningFallback5ModelName;
        if (model == openRouterReasoningFallback6Model) return openRouterReasoningFallback6ModelName;
        if (model == openRouterReasoningFallback7Model) return openRouterReasoningFallback7ModelName;
        if (model == openRouterReasoningFallback8Model) return openRouterReasoningFallback8ModelName;
        if (model == openRouterReasoningFallback9Model) return openRouterReasoningFallback9ModelName;
        if (model == openRouterReasoningFallback10Model) return openRouterReasoningFallback10ModelName;
        return model.getClass().getSimpleName();
    }

    public String getModelProvider(StreamingChatModel model) {
        if (model == null) {
            return "UNKNOWN";
        }
        if (aiModelConfig != null) {
            String dynamicProvider = aiModelConfig.getModelProvider(model);
            if (dynamicProvider != null && !dynamicProvider.isBlank() && !"UNKNOWN".equalsIgnoreCase(dynamicProvider)) {
                return dynamicProvider;
            }
        }
        if (model == geminiPrimaryModel
                || model == geminiFallback1Model
                || model == geminiFallback2Model
                || model == geminiFallback3Model
                || model == geminiFallback4Model
                || model == geminiFallback5Model
                || model == geminiFallback6Model
                || model == geminiFallback7Model) {
            return "GEMINI";
        }
        if (model == groqOssReasoningModel
                || model == groqOssReasoningTextModel
                || model == groqOssReasoningFallback1Model
                || model == groqOssReasoningFallback1TextModel) {
            return "GROQ";
        }
        if (model == openRouterReasoningModel
                || model == openRouterReasoningTextModel
                || model == openRouterReasoningFallback1Model
                || model == openRouterReasoningFallback2Model
                || model == openRouterReasoningFallback3Model
                || model == openRouterReasoningFallback4Model
                || model == openRouterReasoningFallback5Model
                || model == openRouterReasoningFallback6Model
                || model == openRouterReasoningFallback7Model
                || model == openRouterReasoningFallback8Model
                || model == openRouterReasoningFallback9Model
                || model == openRouterReasoningFallback10Model) {
            return "OPENROUTER";
        }
        return "UNKNOWN";
    }

    public String getModelType(StreamingChatModel model) {
        if (model == null) {
            return "reasoning";
        }
        if (model == groqOssReasoningTextModel
                || model == groqOssReasoningFallback1TextModel
                || model == openRouterReasoningTextModel) {
            return "text";
        }
        if (aiModelConfig != null) {
            String dynamicType = aiModelConfig.getModelType(model);
            if (dynamicType != null && !dynamicType.isBlank()) {
                return dynamicType;
            }
        }
        return "reasoning";
    }

    private boolean isOpenRouterReasoningModelName(String modelName) {
        return modelName.equals(openRouterReasoningModelName)
                || modelName.equals(openRouterReasoningFallback1ModelName)
                || modelName.equals(openRouterReasoningFallback2ModelName)
                || modelName.equals(openRouterReasoningFallback3ModelName)
                || modelName.equals(openRouterReasoningFallback4ModelName)
                || modelName.equals(openRouterReasoningFallback5ModelName)
                || modelName.equals(openRouterReasoningFallback6ModelName)
                || modelName.equals(openRouterReasoningFallback7ModelName)
                || modelName.equals(openRouterReasoningFallback8ModelName)
                || modelName.equals(openRouterReasoningFallback9ModelName)
                || modelName.equals(openRouterReasoningFallback10ModelName);
    }

    private boolean resolveRequiresAHP(String userMessage) {
        String normalized = normalize(userMessage);
        // If query asks for unassigned tasks or project status list, bypass AHP directly.
        // E.g., "nhiệm vụ chưa gán", "nhiệm vụ còn trống", "ai làm nhiệm vụ này", etc.
        boolean isListOrStatusQuery = containsAny(normalized, List.of(
                "chua ai", "chua gan", "chua phan", "con trong", "dang trong", 
                "chua co nguoi", "chua co ai", "nhiem vu chua", "task chua",
                "nhiem vu trong", "task trong"
        )) || (containsAny(normalized, List.of("danh sach", "liet ke", "truy van")) 
                && containsAny(normalized, List.of("chua", "trong")));
        if (isListOrStatusQuery) {
            log.info("[SmartRouting] Detected task list or unassigned query -> bypassing AHP");
            return false;
        }

        if (!gatekeeperEnabled) {
            boolean requiresAHP = containsAny(normalized, splitKeywords(ahpFallbackKeywordsRaw));
            log.info("[SmartRouting] Gatekeeper disabled; fast keyword requiresAHP={}", requiresAHP);
            return requiresAHP;
        }

        try {
            boolean requiresAHP = gatekeeperService.requiresAHP(userMessage);
            log.info("[SmartRouting] Gatekeeper requiresAHP={}", requiresAHP);
            return requiresAHP;
        } catch (Exception ex) {
            log.warn("[SmartRouting] Gatekeeper failed; using keyword fallback: {}", ex.getMessage());
            boolean requiresAHP = containsAny(normalized, splitKeywords(ahpFallbackKeywordsRaw));
            log.info("[SmartRouting] Keyword fallback requiresAHP={}", requiresAHP);
            return requiresAHP;
        }
    }

    public String normalize(String text) {
        if (text == null) {
            return "";
        }
        String lower = text.toLowerCase(Locale.ROOT)
                .replace('\u0111', 'd')
                .replace('\u0110', 'd');
        String temp = Normalizer.normalize(lower, Normalizer.Form.NFD);
        String normalized = temp.replaceAll("\\p{M}", "")
                   .replaceAll("[^a-z0-9\\s]", " ")
                   .replaceAll("\\s+", " ")
                   .trim();
        return normalized.replace("gan nhat", "gannhat")
                         .replace("gan day", "ganday");
    }

    public boolean isWriteIntent(String normalizedMsg) {
        if (normalizedMsg == null || normalizedMsg.isBlank()) {
            return false;
        }

        // Exclude read-only queries with unassigned context from being classified as write intent
        if (normalizedMsg.contains("chua duoc giao") || normalizedMsg.contains("chua giao")
                || normalizedMsg.contains("chua duoc phan cong") || normalizedMsg.contains("chua phan cong")
                || normalizedMsg.contains("chua duoc gan") || normalizedMsg.contains("chua gan")
                || normalizedMsg.contains("ai chua") || normalizedMsg.contains("chua ai")
                || normalizedMsg.contains("khong duoc giao") || normalizedMsg.contains("khong giao")) {
            return false;
        }

        List<String> writeKeywords = List.of(
            "tao moi", "tao du an", "tao task", "tao sprint", "tao comment", "tao binh luan",
            "tao project", "create project", "tao nhan", "them nhan", "xoa nhan", "tao cong viec",
            "tao gium", "tao giup", "tao ho", "tao cho", "tao 1", "tao mot", "tao cai", "tao luon", "tao ra",
            "tao ky nang", "tao skill", "tao he thong", "tao them", "tao con", "tao subtask",
            "them moi", "them du an", "them task", "them sprint", "them comment", "them binh luan", "them ky nang", "them skill", "them member", "them thanh vien", "them vao",
            "them mot", "them con", "them subtask",
            "create", "add", "post", "viet comment", "viet binh luan", "viet mo ta",
            "cap nhat", "chinh sua", "sua task", "sua du an", "sua sprint", "sua comment", "sua binh luan", "sua skill", "sua ky nang", "sua lai",
            "doi ten", "doi mo ta", "doi han", "doi deadline", "doi level", "doi vai tro", "doi trang thai", "thay doi deadline", "thay doi han", "thay doi trang thai",
            "update", "patch", "change",
            "xoa task", "xoa du an", "xoa sprint", "xoa comment", "xoa binh luan", "xoa ky nang", "xoa skill", "xoa member", "xoa thanh vien", "xoa bo", "delete", "remove", "archive", "restore",
            "gan cho", "gan luon", "gan task", "gan toi", "gan member", "gan vao", "assign", "reassign",
            "gan admin", "gan user", "gan nhan vien", "gan nguoi", "gan ban", "gan minh", "gan tui", "gan cau",
            "giao cho", "giao task", "giao viec", "giao luon", "giao du an", "giao sprint", "giao nguoi", "giao admin", "giao user", "giao member", "giao thanh vien", "giao tui", "giao minh", "giao ban", "giao ho", "giao gium", "giao giup", "phan cong",
            "complete", "start", "close", "move", "chuyen sang", "chuyen task", "chuyen trang thai", "bat dau", "hoan thanh",
            "dua vao sprint", "dua task", "dua project", "dua sprint", "dua member", "dua thanh vien", "dua comment", "dua binh luan",
            "chuyen cot", "chuyen du an", "chuyen vao",
            "danh dau doc", "doc het thong bao", "doc tat ca thong bao", "doc het", "doc tat ca", "mark read", "mark as read", "read all",
            "tang level", "tang skill", "tang ky nang", "tang cap", "tang len", "giam level", "giam skill", "giam ky nang", "giam cap", "giam di", "giam xuong", "nang level", "nang skill", "nang ky nang", "nang cap", "nang len", "ha level", "ha skill", "ha ky nang", "ha cap", "ha xuong",
            "confirm", "xac nhan", "huy bo", "cancel"
        );
        for (String kw : writeKeywords) {
            if (normalizedMsg.contains(kw)) {
                return true;
            }
        }
        
        List<String> singleWriteWords = List.of(
            "confirm", "cancel", "delete", "remove", "create", "add", "patch", "update"
        );
        for (String word : singleWriteWords) {
            if (normalizedMsg.matches(".*\\b" + word + "\\b.*")) {
                return true;
            }
        }
        return false;
    }

    private boolean containsAny(String text, List<String> keywords) {
        if (text == null || text.isBlank()) {
            return false;
        }

        for (String keyword : keywords) {
            if (!keyword.isBlank() && text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private List<String> splitKeywords(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(","))
                .map(s -> normalize(s.trim()))
                .filter(s -> !s.isBlank())
                .toList();
    }
}
