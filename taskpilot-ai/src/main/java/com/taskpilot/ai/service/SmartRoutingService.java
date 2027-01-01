package com.taskpilot.ai.service;

import com.taskpilot.ai.config.AiModelConfig;
import com.taskpilot.ai.gatekeeper.GatekeeperService;
import com.taskpilot.ai.routing.CandidateChainBuilder;
import com.taskpilot.ai.routing.CopilotModelPolicy;
import com.taskpilot.ai.routing.CopilotRoutingProperties;
import com.taskpilot.ai.routing.ModelCandidate;
import com.taskpilot.ai.tools.selection.ToolSelectionPolicy;
import com.taskpilot.ai.util.TokenEstimationUtil;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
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
import java.util.stream.Collectors;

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
        return route(userMessage, List.of());
    }

    /**
     * @param history the conversation sent to the model. All of it counts towards the token estimate, but the intent
     *                only comes from the message itself and what was said right before it
     */
    public RoutingDecision route(String userMessage, List<ChatMessage> history) {
        String outerUserMessage = stripQuotedPayloads(userMessage);
        String normalized = normalize(outerUserMessage);
        boolean directAssignmentExecution = (isDirectAssignmentExecution(normalized) && !refusesChange(userMessage))
                || continuesAssignment(userMessage, history);
        boolean pendingActionConfirmation = isPendingActionConfirmation(userMessage, normalized);
        boolean requiresAHP = directAssignmentExecution || pendingActionConfirmation ? false : resolveRequiresAHP(outerUserMessage);

        int estimatedTokens = tokenEstimationUtil.estimateTotal(userMessage,
                history.stream().map(SmartRoutingService::textOf).collect(Collectors.joining("\n")));
        log.info("[SmartRouting] Route requested. groqEnabled={}, groqOssReasoningModel={}, groqOssReasoningTextModel={}, openRouterEnabled={}, requiresAHP={}, tokens: {}",
                groqEnabled,
                groqOssReasoningModel != null ? "non-null" : "null",
                groqOssReasoningTextModel != null ? "non-null" : "null",
                openRouterEnabled,
                requiresAHP,
                estimatedTokens);

        // The model decides whether it needs a tool. Guessing it from keywords left ordinary questions without any.
        boolean likelyNeedsTools = !SMALL_TALK_PATTERN.matcher(normalized).matches()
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
        String normalized = normalize(stripQuotedPayloads(message));
        
        if (containsAny(normalized, List.of("task", "subtask", "cong viec", "cong việc", "tao task", "tao cong viec", "tao viec", "viec con", "dau viec", "status", "nhiem vu"))) scopes.add(ToolScope.TASK);
        if (containsAny(normalized, List.of("sprint", "chu ky"))) scopes.add(ToolScope.SPRINT);
        if (containsAny(normalized, List.of("project", "du an"))) scopes.add(ToolScope.PROJECT);
        if (containsAny(normalized, List.of("giao", "gan cho", "gan luon", "gan task", "gan viec", "gan nguoi", "assign", "reassign", "assigned", "unassigned", "assignee", "phan cong", "phu hop", "ai lam", "member", "thanh vien", "recommend", "recommendation", "goi y", "skill", "ky nang", "kỹ năng", "level", "profile", "ho so"))) {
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

    private boolean isDirectAssignmentExecution(String normalized) {
        if (normalized.isBlank()) {
            return false;
        }

        boolean hasAssignmentIntent = containsAny(normalized, ASSIGNMENT_WORDS);
        boolean hasExecutionIntent = containsAny(normalized, List.of(
                "thuc hien", "tien hanh", "ap dung", "lam di", "cap nhat", "xong gan",
                "gan luon", "assign it", "immediately", "execute", "apply", "do it"));
        boolean hasConcreteTask = CONCRETE_TASK_PATTERN.matcher(normalized).find();
        boolean hasSpecificTarget = ASSIGNMENT_TARGET_PATTERN.matcher(normalized).find();

        return hasAssignmentIntent && (hasExecutionIntent || hasConcreteTask || hasSpecificTarget);
    }

    /** True when the user tells the assistant to go ahead with the assignment it has just talked about. */
    public boolean continuesAssignment(String userMessage, List<ChatMessage> history) {
        return GO_AHEAD_PATTERN.matcher(normalize(userMessage)).matches()
                && containsAny(normalize(lastExchange(history).request() + "\n" + lastExchange(history).answer()), ASSIGNMENT_WORDS);
    }

    /**
     * True when only a tool can serve the message: a command, a confirmation, a lookup of the user's own records, or
     * the question who should do a task.
     * Any other message may just as well be answered in words.
     */
    public boolean expectsToolCall(String userMessage, List<ChatMessage> history) {
        String normalized = normalize(stripQuotedPayloads(userMessage));
        if (formTool(userMessage) == null && refusesChange(userMessage)) {
            return false;
        }
        return isWriteIntent(userMessage)
                || isPendingActionConfirmation(userMessage, normalized)
                || continuesAssignment(userMessage, history)
                || ToolSelectionPolicy.asksWhoShouldDoATask(userMessage)
                || (RECORD_LOOKUP_PATTERN.matcher(normalized).find() && !INQUIRY_FRAME_PATTERN.matcher(normalized).find());
    }

    /** The previous message and what the assistant answered: no system prompt, no tool data, not the current message. */
    private record Exchange(String request, String answer) {}

    private static Exchange lastExchange(List<ChatMessage> history) {
        int current = lastUserMessage(history, history.size() - 1);
        int previous = lastUserMessage(history, current - 1);
        return new Exchange(previous < 0 ? "" : textOf(history.get(previous)),
                current < 0 ? "" : history.subList(previous + 1, current).stream().filter(AiMessage.class::isInstance)
                        .map(SmartRoutingService::textOf).collect(Collectors.joining("\n")));
    }

    private static int lastUserMessage(List<ChatMessage> history, int from) {
        int index = from;
        while (index >= 0 && !(history.get(index) instanceof UserMessage)) {
            index--;
        }
        return index;
    }

    private static String textOf(ChatMessage message) {
        return switch (message) {
            case UserMessage user -> user.singleText();
            case AiMessage assistant -> assistant.text() == null ? "" : assistant.text();
            case SystemMessage system -> system.text();
            default -> "";
        };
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
        return CopilotModelPolicy.isRetiredModel(modelName);
    }

    private StreamingChatModel resolveModelByPriority(String type) {
        boolean isTextType = type != null && ("text".equalsIgnoreCase(type) || type.endsWith("text"));
        boolean requiresTools = !isTextType;
        String targetModelType = isTextType ? "text" : "reasoning";
        try {
            List<ModelCandidate> chain = candidateChain(requiresTools);
            for (ModelCandidate candidate : chain) {
                StreamingChatModel resolved = resolveCandidateModel(candidate, targetModelType);
                if (resolved != null) {
                    return resolved;
                }
            }
            log.warn("[SmartRouting] Candidate chain yielded no usable model for type={} (requiresTools={}); failing closed",
                    type, requiresTools);
        } catch (Exception e) {
            log.warn("[SmartRouting] Failed to resolve model via candidateChain(requiresTools={}): {}", requiresTools, e.getMessage());
        }
        return null;
    }

    public StreamingChatModel getModelByProviderAndName(String provider, String modelName, String type) {
        String normalizedProvider = CopilotModelPolicy.normalizeProvider(provider);
        String normalizedModel = CopilotModelPolicy.normalizeModel(modelName);
        if (normalizedModel.isEmpty() || isRetiredModel(normalizedModel)) {
            if (isRetiredModel(normalizedModel)) {
                log.warn("[SmartRouting] Refusing to resolve retired model: provider={}, model={}", normalizedProvider, normalizedModel);
            }
            return null;
        }
        if (!CopilotModelPolicy.isSupportedProvider(normalizedProvider)) {
            log.warn("[SmartRouting] Refusing to resolve unsupported provider: provider={}, model={}", normalizedProvider, normalizedModel);
            return null;
        }
        StreamingChatModel dynamicModel = aiModelConfig.getOrCreateDynamicModel(normalizedProvider, normalizedModel, type);
        if (dynamicModel != null) {
            return dynamicModel;
        }
        boolean isTextType = type != null && ("text".equalsIgnoreCase(type) || type.endsWith("text"));
        if ("GEMINI".equals(normalizedProvider)) {
            if (normalizedModel.equals(geminiModelName)) return geminiPrimaryModel;
            if (normalizedModel.equals(geminiFallback1ModelName)) return geminiFallback1Model;
            if (normalizedModel.equals(geminiFallback2ModelName)) return geminiFallback2Model;
            if (normalizedModel.equals(geminiFallback3ModelName)) return geminiFallback3Model;
            if (normalizedModel.equals(geminiFallback4ModelName)) return geminiFallback4Model;
            if (normalizedModel.equals(geminiFallback5ModelName)) return geminiFallback5Model;
            if (normalizedModel.equals(geminiFallback6ModelName)) return geminiFallback6Model;
            if (normalizedModel.equals(geminiFallback7ModelName)) return geminiFallback7Model;
        } else if ("GROQ".equals(normalizedProvider)) {
            if (normalizedModel.equals(groqReasoningModelName)) {
                return isTextType ? groqOssReasoningTextModel : groqOssReasoningModel;
            }
            if (normalizedModel.equals(groqReasoningFallback1ModelName)) {
                return isTextType ? groqOssReasoningFallback1TextModel : groqOssReasoningFallback1Model;
            }
        } else if ("OPENROUTER".equals(normalizedProvider)) {
            if (normalizedModel.equals(openRouterReasoningModelName)) {
                return isTextType ? openRouterReasoningTextModel : openRouterReasoningModel;
            }
            if (normalizedModel.equals(openRouterReasoningFallback1ModelName)) return openRouterReasoningFallback1Model;
            if (normalizedModel.equals(openRouterReasoningFallback2ModelName)) return openRouterReasoningFallback2Model;
            if (normalizedModel.equals(openRouterReasoningFallback3ModelName)) return openRouterReasoningFallback3Model;
            if (normalizedModel.equals(openRouterReasoningFallback4ModelName)) return openRouterReasoningFallback4Model;
            if (normalizedModel.equals(openRouterReasoningFallback5ModelName)) return openRouterReasoningFallback5Model;
            if (normalizedModel.equals(openRouterReasoningFallback6ModelName)) return openRouterReasoningFallback6Model;
            if (normalizedModel.equals(openRouterReasoningFallback7ModelName)) return openRouterReasoningFallback7Model;
            if (normalizedModel.equals(openRouterReasoningFallback8ModelName)) return openRouterReasoningFallback8Model;
            if (normalizedModel.equals(openRouterReasoningFallback9ModelName)) return openRouterReasoningFallback9Model;
            if (normalizedModel.equals(openRouterReasoningFallback10ModelName)) return openRouterReasoningFallback10Model;
        }
        log.warn("[SmartRouting] No matching model bean or dynamic instance for provider={} model={} type={}",
                normalizedProvider, normalizedModel, type);
        return null;
    }

    public StreamingChatModel getFallbackModel() {
        return resolveModelByPriority("fallback");
    }

    public StreamingChatModel getPrimaryModel() {
        return resolveModelByPriority("primary");
    }

    public StreamingChatModel getReasoningModel() {
        return resolveModelByPriority("reasoning");
    }

    public StreamingChatModel getReasoningTextModel() {
        return resolveModelByPriority("reasoning_text");
    }

    public StreamingChatModel getFallbackTextModel() {
        return resolveModelByPriority("fallback_text");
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

    // Literal quoted payload segments ("...", '...', “...”, ‘...’, `...`).
    // Single-quote branch excludes standalone contractions like "don't" while allowing
    // internal apostrophes inside quoted titles (e.g. 'Don't delete customer data').
    private static final java.util.regex.Pattern QUOTED_PAYLOAD_PATTERN = java.util.regex.Pattern.compile(
            "\"[^\"\\r\\n]{1,300}\""
                    + "|\\u201c[^\\u201d\\r\\n]{1,300}\\u201d"
                    + "|\\u2018[^\\u2019\\r\\n]{1,300}\\u2019"
                    + "|`[^`\\r\\n]{1,300}`"
                    + "|(?<![\\p{L}\\p{N}])'(?:[^'\\r\\n]|(?<=[\\p{L}\\p{N}])'(?=[\\p{L}\\p{N}])){1,300}'(?![\\p{L}\\p{N}])");

    public String stripQuotedPayloads(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        return QUOTED_PAYLOAD_PATTERN.matcher(text).replaceAll(" ");
    }

    /**
     * Separates the outer request intent from paired quoted payload literals before applying
     * question, negation, and inquiry guards. Unquoted trailing text is intentionally preserved
     * (never truncated after words like "tên"/"title") so outer questions ("... như thế nào?")
     * and mixed negations ("... nhưng đừng xóa ...") remain visible. Callers must pass raw text
     * to retain quote boundaries; unquoted or lossy pre-normalized inputs containing guard words
     * fail closed (read-only / ask for clarification).
     */
    public String extractOuterIntentFrame(String message) {
        if (message == null || message.isBlank()) {
            return "";
        }
        return normalize(stripQuotedPayloads(message));
    }

    /** Greetings, thanks and goodbyes with the words around them. A bare "ok" is not: it can answer a question. */
    private static final java.util.regex.Pattern SMALL_TALK_PATTERN = java.util.regex.Pattern.compile(
            "(?:(?:ok|oke|okay|da|vang|a|oi|em|minh|toi|tui|rat)\\s+){0,5}"
                    + "(?:xin chao|chao|hello|hi|hey|alo|cam on|thanks|thank you|tam biet|bye|good morning|good night|chuc ngu ngon)"
                    + "(?:\\s+(?:ban|em|anh|chi|minh|toi|tui|copilot|taskpilot|bot|moi nguoi|cac|nhe|nha|nhi|a|ah|oi|nhieu|rat|lam"
                    + "|buoi|sang|trua|chieu|ngay|moi|tot lanh|da|giup|do|vi|xin chao|chao|hello|hi|cam on|thanks)){0,12}");

    private static final java.util.regex.Pattern CONCRETE_TASK_PATTERN =
            java.util.regex.Pattern.compile("\\btask(?:id)? ?\\d+\\b");

    private static final java.util.regex.Pattern ASSIGNMENT_TARGET_PATTERN =
            java.util.regex.Pattern.compile("\\b(?:cho|to) (?!ai\\b)[a-z0-9]");

    private static final List<String> ASSIGNMENT_WORDS = List.of(
            "phan cong", "giao task", "giao viec", "giao cho", "gan task", "gan viec", "gan cho", "gan luon",
            "chia viec", "assign", "reassign", "assignment", "assignee");

    /** A short order to carry on, such as "ok làm đi", "thực hiện giúp mình". */
    private static final java.util.regex.Pattern GO_AHEAD_PATTERN = java.util.regex.Pattern.compile(
            "(?:(?:ok|oke|okay|u|uh|vang|da|duoc|dong y|yes|vay|the thi|roi)\\s+){0,4}"
                    + "(?:lam|gan|giao|phan cong|assign|thuc hien|tien hanh|ap dung|trien khai|do it|go ahead)"
                    + "(?:\\s+(?:luon|di|ngay|nhe|nha|giup|ho|gium|minh|toi|tui|em|cho|ban|vay|it|now)){0,6}");

    /** A numbered record, a list of records, or the user's own records. */
    private static final String RECORD_NOUNS = "(?:task|tasks|cong viec|nhiem vu|du an|project|projects|sprint|sprints|thong bao"
            + "|notification|notifications|binh luan|comment|comments|cuoc hop|lich hop|meeting|meetings|file|files|tep|tai lieu"
            + "|thanh vien|member|members|workload|ky nang|skill|skills)";
    private static final java.util.regex.Pattern RECORD_LOOKUP_PATTERN = java.util.regex.Pattern.compile(
            "\\b(?:task|cong viec|nhiem vu|du an|project|sprint|cuoc hop|meeting)\\s+(?:id\\s+|so\\s+)?\\d+\\b"
                    + "|\\b(?:danh sach|liet ke|list|show|xem|hien thi|kiem tra)\\s+"
                    + "(?:(?:danh sach|cac|nhung|tat ca|toan bo|all|the)\\s+){0,3}" + RECORD_NOUNS + "\\b"
                    + "|\\b" + RECORD_NOUNS + "\\b(?:\\s+[a-z0-9]+){0,4}\\s+cua\\s+(?:toi|minh|tui|em)\\b"
                    + "|\\bmy\\s+" + RECORD_NOUNS + "\\b");

    private static final java.util.regex.Pattern DUNG_LOOKALIKE_PATTERN = java.util.regex.Pattern.compile(
            "(?iU)\\b(?!đừng\\b|dừng\\b)[dđ][uúùủũụưứừửữự]ng\\b");

    /** "đừng" in a message typed without accents, told apart from "đúng rồi" and "ứng dụng" by the words around it. */
    private static final String DONT = "(?<!\\b(?:ung|noi|su|ap|tac|xay|nguoi)\\s)dung(?!\\s+(?:roi|vay|the|la|han)\\b)";

    private static final java.util.regex.Pattern REFUSAL_PATTERN = java.util.regex.Pattern.compile(
            "^(?:[a-z0-9]+\\s+){0,2}(?:" + DONT + "|huy|cancel|bo qua|de sau|khong can|khong muon)\\b|^khoan\\b"
                    + "|^(?:thoi|khoi|khong|ko|no)(?:\\s+(?:thoi|khoi|can|nua|dau|nhe|nha|a|bo|di|em|ban|cam on)){0,6}$");

    private static final java.util.regex.Pattern POLITE_REQUEST_PATTERN = java.util.regex.Pattern.compile(
            "\\bduoc (?:khong|ko|k|chu)\\b");

    private static final java.util.regex.Pattern QUESTION_WORD_AT_END_PATTERN = java.util.regex.Pattern.compile(
            "\\b(?:gi|nao|sao|dau|ai|may|bao nhieu|khong|chua)$");

    private static final java.util.regex.Pattern NUMBERED_TASK_PATTERN = java.util.regex.Pattern.compile(
            "\\b(?:task|cong viec|nhiem vu)\\s+(?:id\\s+|so\\s+)?\\d+\\b");

    /** The whole message agrees or says to go ahead. */
    private static final java.util.regex.Pattern ACCEPTANCE_PATTERN = java.util.regex.Pattern.compile(
            "(?:(?:ok|oke|okay|u|uh|vang|da|duoc|dung roi|chuan|yes|vay|the|thi|roi)\\s+){0,4}"
                    + "(?:ok|oke|okay|u|uh|vang|da|duoc|dung roi|chuan|yes|dong y|xac nhan|chot|tiep tuc|lam|tao|them|xoa|gui"
                    + "|dat|gan|giao|phan cong|thuc hien|tien hanh|ap dung|trien khai|do it|go ahead)"
                    + "(?:\\s+(?:roi|luon|di|ngay|nhe|nha|giup|ho|gium|minh|toi|tui|em|cho|ban|vay|a|it|now)){0,6}");

    private static final String PROPOSAL_DETAILS = "(?:han|han chot|deadline|ngay bat dau|ngay ket thuc|uu tien|tieu de|ten|mo ta"
            + "|noi dung|do kho|nguoi lam|nguoi thuc hien|nguoi phu trach|sprint|nhan|label|ky nang|skill|vai tro|gio)";

    /** The message opens by changing a detail, a value or the person of a proposal. */
    private static final java.util.regex.Pattern CORRECTION_PATTERN = java.util.regex.Pattern.compile("^(?:[a-z0-9]+\\s+){0,2}(?:"
            // "đổi ưu tiên thành HIGH", "sửa lại tiêu đề"
            + "(?:doi|sua|them|bo|bot|dat|cap nhat|thay|lui|tang|giam|chinh)\\b(?:\\s+[a-z0-9]+){0,2}\\s+" + PROPOSAL_DETAILS + "\\b"
            // "hạn là 10/1", "ưu tiên cao"
            + "|" + PROPOSAL_DETAILS + "\\s+(?:la|thanh|sang|den|cao|thap|trung binh|high|medium|low|urgent|[0-9])"
            // "đổi sang dự án 1"
            + "|(?:doi|sua|dat|de)\\s+(?:lai\\s+)?(?:sang|thanh|vao|qua)\\s+[a-z0-9]+"
            // "giao cho An", but not "giao task 70 cho Lan"
            + "|(?:giao|gan|phan cong)\\s+(?:lai\\s+|luon\\s+)?cho\\s+(?!ai\\b)[a-z0-9]+)");

    /** Forms sent by the chat window. What they are for stands before anything the user typed into them. */
    private static final java.util.regex.Pattern FORM_PATTERN = java.util.regex.Pattern.compile(
            "^(?:Form edits require [^\\n]*\\n)?Structured form response\\n(?:Form Title: [^\\n]*\\n)?Intent: (\\w+)");
    private static final java.util.regex.Pattern ASSIGNMENT_FORM_PATTERN = java.util.regex.Pattern.compile(
            "^Task assignment requirements form\\n[^\\n]*\\nMode: recommend a suitable assignee and prepare ");

    private static final java.util.regex.Pattern NEGATED_WRITE_PATTERN = java.util.regex.Pattern.compile(
            "\\b(" + DONT + "|khong|khong duoc|khong can|khong nen|chua can|chua muon|chua nen|do not|don t|never)\\s+(?:[a-z0-9]+\\s+){0,2}"
                    + "(tao|lap|them|xoa|sua|cap nhat|chinh sua|doi|gan|giao|phan cong|nop|gui duyet|rut|huy|duyet|cham diem|mo lai|danh gia|create|add|delete|remove|update|patch|assign|submit|withdraw|review|reopen|supersede|schedule|confirm|archive|restore)\\b");

    // Direct, yes/no, permission, or WH-questions on the outer intent stay read-only
    // (e.g. "Tạo task như thế nào?", "JWT là gì?", "Xóa dự án này được không?", "Khi nào sprint 2 bắt đầu?").
    private static final java.util.regex.Pattern QUESTION_INTENT_PATTERN = java.util.regex.Pattern.compile(
            "\\b(nhu the nao|la gi|can nhung gi|co nen|lam sao|khi nao|bao gio|o dau|tai sao|vi sao|duoc khong|co sao khong)\\b"
                    + "|\\b(co the|co bi|co mat)\\b.+\\bkhong\\b"
                    + "|\\bda\\b.+\\bchua\\b"
                    + "|\\b(cho ai|cua ai|chua)\\s*$"
                    + "|\\b(du an|project|task|cong viec|nhiem vu|sprint|cuoc hop)\\s+nao\\s*$"
                    + "|^(?:ai\\s+(?:da|duoc|se|dang|la)|(?:xem\\s+)?lich su|du an nao|task nao|sprint nao|nhiem vu nao"
                    + "|can i|could i|may i|should i|would it|is it possible|do i need|have .+ been|has .+ been|did |when (?:does|do|did|will)|who (?:is|was|has|did))\\b");

    // Read-only past-participle list/status filters (e.g. "Xem các task đã hoàn thành", "Danh sách task đã xóa").
    private static final java.util.regex.Pattern READ_ONLY_PAST_FILTER_PATTERN = java.util.regex.Pattern.compile(
            "\\b(xem|liet ke|tim|hien thi|danh sach|cac|nhung)\\s+(?:[a-z0-9]+\\s+){0,4}da\\s+(hoan thanh|xoa|giao|phan cong|luu tru|nop|duyet|bat dau|dong|dat lich|len lich|hen lich)\\b");

    // Mixed command + trailing explanation/guide clause stays fail-closed (e.g. "Tạo task 1 và giải thích quy trình").
    private static final java.util.regex.Pattern MIXED_CONJUNCTION_INQUIRY_PATTERN = java.util.regex.Pattern.compile(
            "\\b(va|nhung|hoac)\\s+(?:cho\\s+)?(giai thich|huong dan|cho vi du|vi du)\\b");

    // Inquiry/guide/example framing that vetoes write intent when it precedes the command in the outer intent frame.
    private static final java.util.regex.Pattern INQUIRY_FRAME_PATTERN = java.util.regex.Pattern.compile(
            "\\b(cho vi du|vi du|giai thich|huong dan|quy trinh|cach)\\b");

    private static final java.util.regex.Pattern ACTION_ENTITY_WRITE_PATTERN = java.util.regex.Pattern.compile(
            "\\b(tao|lap|khoi tao|them|create|add|xoa|go bo|delete|remove|sua|chinh sua|cap nhat|doi|thay doi|update|patch|edit|rename|archive|luu tru|restore|khoi phuc|tham gia|join|roi khoi|leave|di chuyen|nop|gui duyet|rut|huy nop|duyet|cham diem|mo lai|self attest)\\b"
                    + "(?:\\s+[a-z0-9]+){0,5}\\s+"
                    + "\\b(project|du an|task|cong viec|nhiem vu|subtask|sprint|chu ky|comment|binh luan|label|skill|ky nang|member|thanh vien|role|vai tro|quyen|kanban|cot|meeting|cuoc hop|lich hop|bai nop|submission|evaluation|danh gia)\\b");

    // Multi-word domain actions where classifier/object tokens sit between the verb and status/target.
    private static final java.util.regex.Pattern FLEXIBLE_DOMAIN_WRITE_PATTERN = java.util.regex.Pattern.compile(
            "\\bdanh dau\\b(?:\\s+[a-z0-9]+){0,4}\\s+\\bda doc\\b"
                    + "|\\b(gui|dang)\\s+thong bao\\b"
                    + "|\\bthong bao\\s+(?:len|cho nhom|vao nhom|len kenh)\\b"
                    + "|\\bdanh dau\\b(?:\\s+[a-z0-9]+){0,6}\\s+(?:xong|hoan thanh|done)\\b"
                    // "Cho Minh làm task 65", but not "Cho tôi biết ai làm task 65"
                    + "|\\bcho\\s+(?:(?!(?:ai|biet|xem|hoi|nguoi)\\b)[a-z0-9]+\\s+){1,4}lam\\s+(?:task|cong viec|nhiem vu|viec (?:nay|do|kia))\\b"
                    // "Tạo việc viết báo cáo", "Tạo giúp mình 3 việc con", but not "tạo động lực làm việc"
                    + "|\\btao\\s+(?:[a-z0-9]+\\s+){0,3}(?<!\\blam )viec\\b"
                    // "Hạn task 65 lùi 2 ngày", but not "Hạn task 65 bị lùi"
                    + "|\\b(?:han|deadline)\\b(?:\\s+(?!(?:bi|da|duoc)\\b)[a-z0-9]+){0,5}\\s+(?:lui|keo dai)\\b"
                    + "|\\b(?:lui|day|gia|keo dai|rut ngan)\\s+(?:han|deadline)\\b"
                    + "|^(?:hay\\s+|giup\\s+(?:minh|toi|tui)\\s+)?(?:binh luan|comment|nhan xet)\\s+(?:vao|cho|len|duoi)\\b");

    // Matches a grammatical question mark (? followed by whitespace or end of string),
    // ignoring URL query parameters like "https://example.com/doc?id=1".
    private static final java.util.regex.Pattern OUTER_QUESTION_MARK_PATTERN = java.util.regex.Pattern.compile("\\?(?:\\s|$)");

    /** The write tool behind a form sent by the chat window, or null when the message is no such form. */
    public String formTool(String message) {
        if (message == null) {
            return null;
        }
        if (ASSIGNMENT_FORM_PATTERN.matcher(message).find()) {
            return "recommendAndAssignTask";
        }
        java.util.regex.Matcher form = FORM_PATTERN.matcher(message);
        if (!form.find()) {
            return null;
        }
        String intent = form.group(1);
        return switch (intent) {
            case "createTask", "createProject", "createSprint" -> intent;
            default -> intent.startsWith("assign_task_") ? "recommendAndAssignTask" : null;
        };
    }

    /**
     * The tools of the latest proposal that the message accepts ("ok làm đi") or corrects ("đổi hạn sang thứ sáu").
     * Without such a sign it is a request of its own, and nothing is carried over.
     */
    public List<String> continuedTools(String message, List<String> proposedTools) {
        if (message == null || proposedTools.isEmpty() || formTool(message) != null) {
            return List.of();
        }
        // "Không, giao cho An nhé" and "Đúng, đổi thành HIGH" correct or accept; the first word refuses nothing
        String reply = message.replaceFirst("(?iu)^\\s*(?:không|khong|ko|no|đúng)\\s*[,.]\\s*(?=\\S)", "");
        String text = extractOuterIntentFrame(reply);
        if (refusesChange(reply) || refusesAltogether(reply) || INQUIRY_FRAME_PATTERN.matcher(text).find()) {
            return List.of();
        }
        if (ACCEPTANCE_PATTERN.matcher(text).matches()) {
            return proposedTools;
        }
        boolean corrects = CORRECTION_PATTERN.matcher(text).find() && !NUMBERED_TASK_PATTERN.matcher(text).find()
                && (!isQuestionOrRefusal(reply) || POLITE_REQUEST_PATTERN.matcher(text).find());
        // A deletion has no details to correct
        return corrects ? proposedTools.stream().filter(tool -> !tool.matches("(?:delete|remove|archive|leave).*")).toList()
                : List.of();
    }

    /**
     * What the message asks for. When the assistant asked back about a command, as in "cho dự án nào?", the answer
     * "dự án 2" still belongs to that command.
     *
     * @param latestAnswer the last thing the assistant said, as it is stored
     */
    public String requestBehind(String message, String latestAnswer, List<ChatMessage> history) {
        String command = lastExchange(history).request();
        return latestAnswer.contains("?") && isWriteIntent(command) && isAnswerTo(latestAnswer, message)
                ? command + "\n" + message : message;
    }

    /** A few words, or a longer sentence that takes up something from the question. */
    private boolean isAnswerTo(String question, String message) {
        String text = extractOuterIntentFrame(message);
        if (text.isBlank() || isQuestionOrRefusal(message) || refusesAltogether(message)
                || INQUIRY_FRAME_PATTERN.matcher(text).find() || QUESTION_WORD_AT_END_PATTERN.matcher(text).find()) {
            return false;
        }
        String[] words = text.split(" ");
        if (words.length <= 6) {
            return true;
        }
        String asked = " " + normalize(question) + " ";
        return java.util.stream.IntStream.range(1, words.length)
                .anyMatch(i -> asked.contains(" " + words[i - 1] + " " + words[i] + " "));
    }

    /** "Đừng xóa ...", "không cần tạo ..." */
    private boolean refusesChange(String message) {
        return NEGATED_WRITE_PATTERN.matcher(refusalFrame(message)).find();
    }

    /** "Thôi", "khoan đã", "không cần nữa" */
    private boolean refusesAltogether(String message) {
        return REFUSAL_PATTERN.matcher(refusalFrame(message)).find();
    }

    /**
     * Without accents "đừng" (don't) looks like "đúng", "dùng" and the end of "ứng dụng" or "nội dung". A message
     * written with accents tells them apart, so there only "đừng" and "dừng" are left standing.
     */
    private String refusalFrame(String message) {
        String outer = Normalizer.normalize(stripQuotedPayloads(message), Normalizer.Form.NFC);
        boolean accented = outer.chars().anyMatch(c -> c > 127 && Character.isLetter(c));
        return normalize(accented ? DUNG_LOOKALIKE_PATTERN.matcher(outer).replaceAll(" ") : outer);
    }

    /** Questions, refusals and lists of what was done: nothing in them asks for a change. */
    private boolean isQuestionOrRefusal(String message) {
        String outerRaw = stripQuotedPayloads(message);
        // An explicit question mark outside quoted payloads signals a question/confirmation request, not a direct write.
        if (OUTER_QUESTION_MARK_PATTERN.matcher(outerRaw).find()) {
            return true;
        }
        String intentFrame = normalize(outerRaw);

        // Exclude read-only queries with unassigned context from being classified as write intent
        if (intentFrame.contains("chua duoc giao") || intentFrame.contains("chua giao")
                || intentFrame.contains("chua duoc phan cong") || intentFrame.contains("chua phan cong")
                || intentFrame.contains("chua duoc gan") || intentFrame.contains("chua gan")
                || intentFrame.contains("ai chua") || intentFrame.contains("chua ai")
                || intentFrame.contains("khong duoc giao") || intentFrame.contains("khong giao")) {
            return true;
        }

        // Apply negation, question, past-participle filter, and mixed-inquiry guards strictly to the outer intent frame.
        return refusesChange(message)
                || QUESTION_INTENT_PATTERN.matcher(intentFrame).find()
                || READ_ONLY_PAST_FILTER_PATTERN.matcher(intentFrame).find()
                || MIXED_CONJUNCTION_INQUIRY_PATTERN.matcher(intentFrame).find();
    }

    public boolean isWriteIntent(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        if (formTool(message) != null) {
            return true;
        }
        if (isQuestionOrRefusal(message)) {
            return false;
        }
        String intentFrame = extractOuterIntentFrame(message);
        if (intentFrame.isBlank()) {
            return false;
        }

        java.util.regex.Matcher inquiryMatcher = INQUIRY_FRAME_PATTERN.matcher(intentFrame);
        int inquiryStart = inquiryMatcher.find() ? inquiryMatcher.start() : -1;

        java.util.regex.Matcher actionEntityMatcher = ACTION_ENTITY_WRITE_PATTERN.matcher(intentFrame);
        if (actionEntityMatcher.find()) {
            return inquiryStart < 0 || actionEntityMatcher.start() < inquiryStart;
        }

        java.util.regex.Matcher flexibleDomainMatcher = FLEXIBLE_DOMAIN_WRITE_PATTERN.matcher(intentFrame);
        if (flexibleDomainMatcher.find()) {
            return inquiryStart < 0 || flexibleDomainMatcher.start() < inquiryStart;
        }

        List<String> writeKeywords = List.of(
            "tao moi", "tao du an", "tao task", "tao sprint", "tao comment", "tao binh luan",
            "tao project", "create project", "tao nhan", "them nhan", "xoa nhan", "tao cong viec",
            "tao gium", "tao giup", "tao ho", "tao cho", "tao 1", "tao mot", "tao cai", "tao luon", "tao ra",
            "tao ky nang", "tao skill", "tao he thong", "tao them", "tao con", "tao subtask",
            "them moi", "them du an", "them task", "them sprint", "them comment", "them binh luan", "them ky nang", "them skill", "them member", "them thanh vien", "them vao",
            "them mot", "them con", "them subtask",
            "create", "add", "post", "viet comment", "viet binh luan", "viet mo ta",
            "cap nhat", "chinh sua", "sua task", "sua du an", "sua sprint", "sua comment", "sua binh luan", "sua skill", "sua ky nang", "sua lai", "sua danh gia",
            "doi ten", "doi mo ta", "doi han", "doi deadline", "doi level", "doi vai tro", "doi trang thai", "thay doi deadline", "thay doi han", "thay doi trang thai",
            "update", "patch", "change",
            "xoa task", "xoa du an", "xoa sprint", "xoa comment", "xoa binh luan", "xoa ky nang", "xoa skill", "xoa member", "xoa thanh vien", "xoa bo", "delete", "remove", "archive", "luu tru du an", "luu tru project", "restore", "tham gia du an", "roi khoi du an",
            "gan cho", "gan luon", "gan task", "gan toi", "gan member", "gan vao", "assign", "reassign",
            "gan admin", "gan user", "gan nhan vien", "gan nguoi", "gan ban", "gan minh", "gan tui", "gan cau",
            "giao cho", "giao task", "giao viec", "giao luon", "giao du an", "giao sprint", "giao nguoi", "giao admin", "giao user", "giao member", "giao thanh vien", "giao tui", "giao minh", "giao ban", "giao ho", "giao gium", "giao giup", "phan cong",
            "complete", "start", "close", "move", "di chuyen task", "chuyen sang", "chuyen task", "chuyen trang thai", "bat dau", "hoan thanh",
            "dua vao sprint", "dua task", "dua project", "dua sprint", "dua member", "dua thanh vien", "dua comment", "dua binh luan",
            "chuyen cot", "chuyen du an", "chuyen vao",
            "danh dau doc", "doc het thong bao", "doc tat ca thong bao", "doc het", "doc tat ca", "mark read", "mark as read", "read all",
            "dat lich", "len lich", "hen lich",
            "gui thong bao", "dang thong bao", "broadcast", "announcement", "gui len kenh", "gui vao nhom",
            "tang level", "tang skill", "tang ky nang", "tang cap", "tang len", "giam level", "giam skill", "giam ky nang", "giam cap", "giam di", "giam xuong", "nang level", "nang skill", "nang ky nang", "nang cap", "nang len", "ha level", "ha skill", "ha ky nang", "ha cap", "ha xuong",
            "confirm", "xac nhan", "huy bo", "cancel",
            "nop bai", "nop task", "gui duyet", "submit", "withdraw", "rut lai", "rut bai nop", "huy nop",
            "reopen", "mo lai", "supersede", "duyet task", "duyet bai", "review task", "self attest", "cham diem task"
        );
        for (String kw : writeKeywords) {
            java.util.regex.Matcher kwMatcher = java.util.regex.Pattern
                    .compile("\\b" + java.util.regex.Pattern.quote(kw) + "\\b")
                    .matcher(intentFrame);
            if (kwMatcher.find() && (inquiryStart < 0 || kwMatcher.start() < inquiryStart)) {
                return true;
            }
        }
        return false;
    }

    /** Whole words only (an English plural counts): "ngắn gọn" does not contain "gán". */
    private boolean containsAny(String text, List<String> keywords) {
        if (text == null || text.isBlank()) {
            return false;
        }

        for (String keyword : keywords) {
            if (!keyword.isBlank() && java.util.regex.Pattern
                    .compile("\\b" + java.util.regex.Pattern.quote(keyword) + "s?\\b").matcher(text).find()) {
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
