CREATE TABLE public.user_preferences (
    user_id BIGINT PRIMARY KEY REFERENCES public.users(id) ON DELETE CASCADE,
    in_app_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    push_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    notify_chat_mentions BOOLEAN NOT NULL DEFAULT TRUE,
    notify_chat_replies BOOLEAN NOT NULL DEFAULT TRUE,
    notify_meeting_started BOOLEAN NOT NULL DEFAULT TRUE,
    notify_task_assigned BOOLEAN NOT NULL DEFAULT TRUE,
    notify_task_comments BOOLEAN NOT NULL DEFAULT TRUE,
    notify_deadlines BOOLEAN NOT NULL DEFAULT TRUE,
    mute_all_notifications BOOLEAN NOT NULL DEFAULT FALSE,
    calendar_default_view VARCHAR(16) NOT NULL DEFAULT 'AGENDA',
    calendar_time_scale INTEGER NOT NULL DEFAULT 60,
    chat_enter_to_send BOOLEAN NOT NULL DEFAULT TRUE,
    sound_effects_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_user_preferences_calendar_view
        CHECK (calendar_default_view IN ('WEEK','WORK_WEEK','DAY','MONTH','AGENDA')),
    CONSTRAINT ck_user_preferences_time_scale CHECK (calendar_time_scale IN (30, 60))
);

REVOKE ALL ON TABLE public.user_preferences FROM PUBLIC;
ALTER TABLE public.user_preferences ENABLE ROW LEVEL SECURITY;
CREATE POLICY deny_all_user_preferences ON public.user_preferences
    FOR ALL TO PUBLIC USING (false) WITH CHECK (false);
