-- P9: Adaptive batch learning scopes, frozen proposals, frozen sample manifests,
-- append-only audit events, and additive snapshot baseline_fingerprint column.
-- Legacy V41 public.adaptive_weight_proposals is preserved untouched.

ALTER TABLE public.recommendation_snapshots
    ADD COLUMN IF NOT EXISTS baseline_fingerprint VARCHAR(64) NULL;

CREATE TABLE public.adaptive_batch_scopes (
    scope_id           VARCHAR(64) PRIMARY KEY,
    project_id         BIGINT      NOT NULL,
    manager_id         BIGINT      NOT NULL,
    heuristic_mode     VARCHAR(32) NOT NULL,
    active_proposal_id VARCHAR(64) NULL,
    scope_revision     BIGINT      NOT NULL DEFAULT 0,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ux_adaptive_batch_scopes_key UNIQUE (project_id, manager_id, heuristic_mode),
    CONSTRAINT chk_adaptive_batch_scopes_mode CHECK (heuristic_mode IN ('BALANCED'))
);

CREATE INDEX idx_adaptive_batch_scopes_project
    ON public.adaptive_batch_scopes (project_id, manager_id);

REVOKE ALL ON TABLE public.adaptive_batch_scopes FROM PUBLIC;
ALTER TABLE public.adaptive_batch_scopes ENABLE ROW LEVEL SECURITY;
CREATE POLICY deny_all_adaptive_batch_scopes
    ON public.adaptive_batch_scopes
    FOR ALL
    TO PUBLIC
    USING (false)
    WITH CHECK (false);

CREATE TABLE public.adaptive_batch_proposals (
    proposal_id                    VARCHAR(64)      PRIMARY KEY,
    scope_id                       VARCHAR(64)      NOT NULL REFERENCES public.adaptive_batch_scopes(scope_id),
    project_id                     BIGINT           NOT NULL,
    manager_id                     BIGINT           NOT NULL,
    heuristic_mode                 VARCHAR(32)      NOT NULL,
    status                         VARCHAR(32)      NOT NULL,
    baseline_fit_weight            DOUBLE PRECISION NOT NULL,
    baseline_load_weight           DOUBLE PRECISION NOT NULL,
    baseline_performance_weight    DOUBLE PRECISION NOT NULL,
    candidate_fit_weight           DOUBLE PRECISION NOT NULL,
    candidate_load_weight          DOUBLE PRECISION NOT NULL,
    candidate_performance_weight   DOUBLE PRECISION NOT NULL,
    baseline_alpha                 DOUBLE PRECISION NOT NULL,
    selected_alpha                 DOUBLE PRECISION NOT NULL,
    l1_distance                    DOUBLE PRECISION NOT NULL,
    candidate_differs_from_baseline BOOLEAN         NOT NULL,
    baseline_fingerprint           VARCHAR(64)      NOT NULL,
    weight_version                 VARCHAR(64)      NOT NULL,
    manifest_version               VARCHAR(64)      NOT NULL,
    scorer_version                 VARCHAR(64)      NOT NULL,
    normalization_version          VARCHAR(64)      NOT NULL,
    algorithm_version              VARCHAR(64)      NOT NULL,
    evaluation_policy_version      VARCHAR(64)      NOT NULL,
    cutoff_at                      TIMESTAMPTZ      NOT NULL,
    evaluation_as_of               TIMESTAMPTZ      NULL,
    train_sample_count             INTEGER          NOT NULL,
    validation_sample_count        INTEGER          NOT NULL DEFAULT 0,
    train_manifest_sha256          VARCHAR(64)      NOT NULL,
    validation_manifest_sha256     VARCHAR(64)      NULL,
    manifest_sha256                VARCHAR(64)      NOT NULL,
    train_metrics_json             JSONB            NOT NULL,
    validation_metrics_json        JSONB            NULL,
    exclusions_json                JSONB            NOT NULL,
    limitations_json               JSONB            NOT NULL,
    gate_reason                    VARCHAR(64)      NULL,
    holdout_reused                 BOOLEAN          NOT NULL DEFAULT FALSE,
    ever_activated                 BOOLEAN          NOT NULL DEFAULT FALSE,
    created_by_user_id             BIGINT           NOT NULL,
    created_at                     TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    evaluated_by_user_id           BIGINT           NULL,
    evaluated_at                   TIMESTAMPTZ      NULL,
    approved_by_user_id            BIGINT           NULL,
    approved_at                    TIMESTAMPTZ      NULL,
    approval_reason                VARCHAR(500)     NULL,
    activated_by_user_id           BIGINT           NULL,
    activated_at                   TIMESTAMPTZ      NULL,
    invalidated_at                 TIMESTAMPTZ      NULL,
    invalidation_reason            VARCHAR(128)     NULL,
    idempotency_key                VARCHAR(128)     NULL,
    request_payload_sha256         VARCHAR(64)      NULL,
    version                        BIGINT           NOT NULL DEFAULT 0,
    CONSTRAINT ux_adaptive_batch_proposals_weight_ver UNIQUE (weight_version),
    CONSTRAINT chk_adaptive_batch_proposals_status CHECK (
        status IN (
            'WAITING_VALIDATION',
            'REVIEWABLE',
            'NO_IMPROVEMENT',
            'APPROVED',
            'ACTIVE',
            'SUPERSEDED',
            'INVALIDATED'
        )
    ),
    CONSTRAINT chk_adaptive_batch_proposals_mode CHECK (heuristic_mode IN ('BALANCED')),
    CONSTRAINT chk_adaptive_batch_proposals_weight_ver_len CHECK (length(weight_version) <= 64)
);

ALTER TABLE public.adaptive_batch_scopes
    ADD CONSTRAINT fk_adaptive_batch_scopes_active_proposal
    FOREIGN KEY (active_proposal_id) REFERENCES public.adaptive_batch_proposals(proposal_id);

CREATE INDEX idx_adaptive_batch_proposals_scope_created
    ON public.adaptive_batch_proposals (scope_id, created_at DESC);

CREATE INDEX idx_adaptive_batch_proposals_project_mgr
    ON public.adaptive_batch_proposals (project_id, manager_id, heuristic_mode, created_at DESC);

CREATE INDEX idx_adaptive_batch_proposals_val_hash
    ON public.adaptive_batch_proposals (scope_id, validation_manifest_sha256)
    WHERE validation_manifest_sha256 IS NOT NULL;

CREATE UNIQUE INDEX ux_adaptive_batch_proposals_actor_idemp
    ON public.adaptive_batch_proposals (created_by_user_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

REVOKE ALL ON TABLE public.adaptive_batch_proposals FROM PUBLIC;
ALTER TABLE public.adaptive_batch_proposals ENABLE ROW LEVEL SECURITY;
CREATE POLICY deny_all_adaptive_batch_proposals
    ON public.adaptive_batch_proposals
    FOR ALL
    TO PUBLIC
    USING (false)
    WITH CHECK (false);

CREATE TABLE public.adaptive_batch_proposal_samples (
    sample_id                     VARCHAR(64) PRIMARY KEY,
    proposal_id                   VARCHAR(64) NOT NULL REFERENCES public.adaptive_batch_proposals(proposal_id),
    project_id                    BIGINT      NOT NULL,
    partition_type                VARCHAR(16) NOT NULL,
    row_id                        VARCHAR(64) NOT NULL,
    snapshot_id                   VARCHAR(64) NOT NULL,
    decision_id                   VARCHAR(64) NOT NULL,
    task_id                       BIGINT      NOT NULL,
    evaluation_id                 BIGINT      NOT NULL,
    evaluation_version            INTEGER     NOT NULL,
    decision_at                   TIMESTAMPTZ NOT NULL,
    reviewed_at                   TIMESTAMPTZ NOT NULL,
    selected_candidate_id         BIGINT      NOT NULL,
    recommended_candidate_id      BIGINT      NULL,
    decision_type                 VARCHAR(32) NOT NULL,
    source_weight_version         VARCHAR(64) NOT NULL,
    source_baseline_fingerprint   VARCHAR(64) NOT NULL,
    source_scoring_model_version  VARCHAR(64) NOT NULL,
    source_normalization_contract VARCHAR(64) NOT NULL,
    has_default_performance       BOOLEAN     NOT NULL DEFAULT FALSE,
    chosen_quality_rating         INTEGER     NULL,
    chosen_on_time                BOOLEAN     NULL,
    features_json                 JSONB       NOT NULL,
    manifest_digest               VARCHAR(64) NOT NULL,
    created_at                    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ux_adaptive_batch_samples_prop_part_row UNIQUE (proposal_id, partition_type, row_id),
    CONSTRAINT ux_adaptive_batch_samples_prop_task UNIQUE (proposal_id, task_id),
    CONSTRAINT chk_adaptive_batch_samples_partition CHECK (partition_type IN ('TRAIN', 'VALIDATION'))
);

CREATE INDEX idx_adaptive_batch_samples_proposal
    ON public.adaptive_batch_proposal_samples (proposal_id, partition_type, decision_at ASC);

CREATE INDEX idx_adaptive_batch_samples_eval
    ON public.adaptive_batch_proposal_samples (evaluation_id, evaluation_version);

REVOKE ALL ON TABLE public.adaptive_batch_proposal_samples FROM PUBLIC;
ALTER TABLE public.adaptive_batch_proposal_samples ENABLE ROW LEVEL SECURITY;
CREATE POLICY deny_all_adaptive_batch_proposal_samples
    ON public.adaptive_batch_proposal_samples
    FOR ALL
    TO PUBLIC
    USING (false)
    WITH CHECK (false);

CREATE TABLE public.adaptive_batch_audit_events (
    event_id               VARCHAR(64)  PRIMARY KEY,
    scope_id               VARCHAR(64)  NOT NULL REFERENCES public.adaptive_batch_scopes(scope_id),
    project_id             BIGINT       NOT NULL,
    manager_id             BIGINT       NOT NULL,
    heuristic_mode         VARCHAR(32)  NOT NULL,
    proposal_id            VARCHAR(64)  NULL REFERENCES public.adaptive_batch_proposals(proposal_id),
    event_type             VARCHAR(32)  NOT NULL,
    actor_user_id          BIGINT       NULL,
    occurred_at            TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    reason                 VARCHAR(500) NULL,
    old_active_proposal_id VARCHAR(64)  NULL,
    new_active_proposal_id VARCHAR(64)  NULL,
    old_scope_revision     BIGINT       NULL,
    new_scope_revision     BIGINT       NULL,
    idempotency_key        VARCHAR(128) NULL,
    request_payload_sha256 VARCHAR(64)  NULL,
    details_json           JSONB        NULL,
    CONSTRAINT chk_adaptive_batch_audit_type CHECK (
        event_type IN ('GENERATE', 'EVALUATE', 'APPROVE', 'ACTIVATE', 'ROLLBACK', 'INVALIDATE')
    )
);

CREATE INDEX idx_adaptive_batch_audit_scope_time
    ON public.adaptive_batch_audit_events (scope_id, occurred_at DESC);

CREATE UNIQUE INDEX ux_adaptive_batch_audit_idemp
    ON public.adaptive_batch_audit_events (scope_id, event_type, actor_user_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL AND actor_user_id IS NOT NULL;

CREATE UNIQUE INDEX ux_adaptive_batch_audit_prop_inv
    ON public.adaptive_batch_audit_events (proposal_id, event_type)
    WHERE event_type = 'INVALIDATE' AND proposal_id IS NOT NULL;

REVOKE ALL ON TABLE public.adaptive_batch_audit_events FROM PUBLIC;
ALTER TABLE public.adaptive_batch_audit_events ENABLE ROW LEVEL SECURITY;
CREATE POLICY deny_all_adaptive_batch_audit_events
    ON public.adaptive_batch_audit_events
    FOR ALL
    TO PUBLIC
    USING (false)
    WITH CHECK (false);

