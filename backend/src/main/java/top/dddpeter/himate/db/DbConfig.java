package top.dddpeter.himate.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.sql.Statement;
import java.util.Properties;

/**
 * SQLite 数据源与建库初始化。
 *
 * <p>库文件默认位于用户目录 {@code ~/.himate/db/himate.db}（{@code himate.db.path} 可覆盖）。
 * 运行时目录与库文件不存在则自动创建；三张表（sessions/messages/app_config）用
 * CREATE TABLE IF NOT EXISTS 幂等建表。开启 WAL + busy_timeout 以支撑多线程读写。
 */
@Configuration
public class DbConfig {

    private static final Logger log = LoggerFactory.getLogger(DbConfig.class);

    /** 显式暴露 DataSource Bean（否则 DataSourceAutoConfiguration 会尝试建 Hikari 池并因缺配置失败）。 */
    @Bean
    public org.springframework.jdbc.datasource.SimpleDriverDataSource appDataSource(
            @Value("${himate.db.path:}") String dbPath) throws Exception {
        Path file = resolveDbFile(dbPath);
        Files.createDirectories(file.getParent());

        var dataSource = new SimpleDriverDataSource();
        dataSource.setDriverClass(Class.forName("org.sqlite.JDBC").asSubclass(Driver.class));
        dataSource.setUrl("jdbc:sqlite:" + file.toAbsolutePath());
        Properties props = new Properties();
        props.setProperty("busy_timeout", "5000");
        dataSource.setConnectionProperties(props);
        return dataSource;
    }

    @Bean
    public JdbcTemplate appJdbcTemplate(org.springframework.jdbc.datasource.SimpleDriverDataSource appDataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(appDataSource);
        initSchema(jdbc);
        log.info("SQLite 就绪: {}（sessions/messages/projects/app_config/model_providers/media_providers/shell_history）",
                appDataSource.getUrl());
        return jdbc;
    }

    /** A2A 任务表 CRUD（PLAN-A2A）：与 appJdbcTemplate 同生命周期。 */
    @Bean
    public top.dddpeter.himate.a2a.A2aTaskStore a2aTaskStore(JdbcTemplate appJdbcTemplate) {
        return new top.dddpeter.himate.a2a.A2aTaskStore(appJdbcTemplate);
    }

    /** A2A 对端凭证/出站对端 CRUD（PLAN-A2A-V1 批次 S/O）：只存 SHA-256 hash，不含明文 token。 */
    @Bean
    public top.dddpeter.himate.a2a.A2aPeerStore a2aPeerStore(JdbcTemplate appJdbcTemplate) {
        return new top.dddpeter.himate.a2a.A2aPeerStore(appJdbcTemplate);
    }

    /** 解析库文件路径：默认 ~/.himate/db/himate.db；支持 ~ 前缀。 */
    public static Path resolveDbFile(String dbPath) {
        String raw = (dbPath == null || dbPath.isBlank())
                ? "~/.himate/db/himate.db" : dbPath.trim();
        String home = System.getProperty("user.home");
        String expanded = raw.startsWith("~") ? home + raw.substring(1) : raw;
        Path p = Path.of(expanded);
        return Files.isDirectory(p) ? p.resolve("himate.db") : p;
    }

    /** 幂等建表（独立出来便于单测复用）。 */
    public static void initSchema(JdbcTemplate jdbc) {
        jdbc.execute("PRAGMA journal_mode=WAL");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS sessions (
                    id           TEXT PRIMARY KEY,
                    title        TEXT NOT NULL DEFAULT '新会话',
                    created_at   INTEGER NOT NULL DEFAULT 0,
                    updated_at   INTEGER NOT NULL DEFAULT 0,
                    title_source TEXT NOT NULL DEFAULT 'auto',  -- auto=兜底/首条摘要 / semantic=LLM 语义标题 / user=用户重命名
                    archived     INTEGER NOT NULL DEFAULT 0,    -- 1=已归档（隐藏不删，可恢复）
                    pinned       INTEGER NOT NULL DEFAULT 0     -- 1=已置顶（侧栏置顶分区，仅未归档会话可置顶）
                )""");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS projects (
                    id         TEXT PRIMARY KEY,
                    name       TEXT NOT NULL,
                    dir        TEXT,                     -- 工作目录（归一化绝对路径；NULL=纯分组项目）
                    env_json   TEXT,                     -- 环境变量覆盖 JSON（shell 子进程，≤4KB）
                    created_at INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL DEFAULT 0
                )""");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS messages (
                    session_id TEXT    NOT NULL,
                    id         TEXT    NOT NULL,
                    payload    TEXT    NOT NULL,
                    timestamp  INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (session_id, id)
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_messages_session ON messages(session_id, timestamp)");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS app_config (
                    key        TEXT PRIMARY KEY,
                    value      TEXT NOT NULL,
                    updated_at INTEGER NOT NULL DEFAULT 0
                )""");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS auth_credential (
                    id            INTEGER PRIMARY KEY CHECK (id = 1),  -- 单用户：永远只有一行
                    password_hash TEXT NOT NULL,                        -- BCrypt(strength 10)
                    token_version INTEGER NOT NULL DEFAULT 1,           -- 改密码 +1，旧 JWT 全失效
                    created_at    INTEGER NOT NULL DEFAULT 0,
                    updated_at    INTEGER NOT NULL DEFAULT 0
                )""");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS model_providers (
                    id          TEXT PRIMARY KEY,
                    name        TEXT NOT NULL,
                    protocol    TEXT NOT NULL,
                    base_url    TEXT,
                    api_key     TEXT,
                    model       TEXT,
                    max_tokens  INTEGER,
                    streaming   INTEGER NOT NULL DEFAULT 1,
                    reasoning   INTEGER NOT NULL DEFAULT 0,
                    vision      INTEGER,          -- NULL=未标注（按支持处理）
                    enabled     INTEGER NOT NULL DEFAULT 1,  -- 0=关闭：不进选择器、不参与默认回退
                    context_window INTEGER,
                    created_at  INTEGER NOT NULL DEFAULT 0,
                    updated_at  INTEGER NOT NULL DEFAULT 0
                )""");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS shell_history (
                    id          INTEGER PRIMARY KEY AUTOINCREMENT,
                    command     TEXT    NOT NULL,
                    mode        TEXT    NOT NULL,
                    exit_code   INTEGER NOT NULL DEFAULT 0,
                    duration_ms INTEGER NOT NULL DEFAULT 0,
                    truncated   INTEGER NOT NULL DEFAULT 0,
                    summary     TEXT,
                    created_at  INTEGER NOT NULL DEFAULT 0
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_shell_history_created ON shell_history(created_at)");
        // 会话记忆压缩的检查点：被移出上下文窗口的原始消息整段归档（供 recallHistory 回溯）
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS memory_checkpoints (
                    session_id    TEXT NOT NULL,
                    seq           INTEGER NOT NULL,            -- 会话内递增
                    kind          TEXT NOT NULL DEFAULT 'COMPACT', -- COMPACT=摘要压缩 / HARD_TRIM=硬裁剪
                    created_at    INTEGER NOT NULL DEFAULT 0,
                    message_count INTEGER NOT NULL DEFAULT 0,
                    est_tokens    INTEGER NOT NULL DEFAULT 0,  -- 归档片段的估算 token
                    summary       TEXT,                        -- 对应的摘要（硬裁剪为 NULL）
                    messages      TEXT NOT NULL,               -- 原始消息 JSON（ChatMessageSerializer）
                    PRIMARY KEY (session_id, seq)
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_memory_checkpoints_session"
                + " ON memory_checkpoints(session_id, seq)");
        // 会话任务清单（todo_write，吸收自 agentscope-java builtin/TodoTools 的全量替换语义）：
        // PLAN-TASK-RAIL：批次化——同一会话多批清单共存，旧批封批只读；seq 会话内全局递增
        initTodosTable(jdbc);
        // Agent 回合持久化：一次流式回复的生命周期（含未完成工具调用与审批记录，JSON 列）。
        // 日志性质——写失败不影响对话；status 见 AgentTurnStore 常量（RUNNING/AWAITING_APPROVAL/COMPLETED/FAILED/INTERRUPTED）
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agent_turns (
                    id                 TEXT PRIMARY KEY,
                    session_id         TEXT NOT NULL,
                    status             TEXT NOT NULL,
                    rounds             INTEGER NOT NULL DEFAULT 0,
                    user_message       TEXT,               -- 原始用户消息（中断横幅重发用）
                    task_goal          TEXT,               -- 任务链目标（续跑继承，任务锚点/摘要注入共用）
                    family             TEXT,               -- 链路家族 chat/research（断点续跑按原家族直派，绕过意图重分类）
                    pending_tools_json TEXT,               -- [{"id","name","arguments"}] 未收到结果的工具调用
                    approvals_json     TEXT,               -- [{"confirmId","kind","description",
                                                            --  "state","requestedAt","settledAt"}]
                    error              TEXT,
                    created_at         INTEGER NOT NULL DEFAULT 0,
                    updated_at         INTEGER NOT NULL DEFAULT 0
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_agent_turns_session ON agent_turns(session_id, created_at)");
        // 任务链目标列（PLAN-CONTEXT-ANCHOR L3）：续跑回合继承原始目标，旧库补列幂等
        addColumnIfMissing(jdbc, "ALTER TABLE agent_turns ADD COLUMN task_goal TEXT");
        // 链路家族列（PLAN-TURN-RESUME）：断点续跑按存档家族直派，旧库补列幂等
        addColumnIfMissing(jdbc, "ALTER TABLE agent_turns ADD COLUMN family TEXT");
        // 续跑抢占标志（PLAN-SUBAGENT-MVP P2-1）：前后端续跑互斥，旧库补列幂等
        addColumnIfMissing(jdbc, "ALTER TABLE agent_turns ADD COLUMN auto_resume_claimed INTEGER DEFAULT 0");
        // 续跑阻塞原因（PLAN-SUBAGENT-MVP P2-1）：段数撞顶等人工介入场景的落库痕迹，旧库补列幂等
        addColumnIfMissing(jdbc, "ALTER TABLE agent_turns ADD COLUMN resume_blocker TEXT");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS coupon_records (
                    id          INTEGER PRIMARY KEY AUTOINCREMENT,
                    claim_date  TEXT    NOT NULL,             -- 领取日期 yyyy-MM-dd（每天一码，同日幂等查询键）
                    coupon_name TEXT    NOT NULL,
                    amount      TEXT    NOT NULL DEFAULT '',  -- 面额展示文本（如 ¥8）
                    expiry      TEXT    NOT NULL DEFAULT '',  -- 有效期展示文本
                    status      TEXT    NOT NULL DEFAULT 'SUCCESS', -- SUCCESS / ALREADY / FAILED
                    error_code  TEXT    NOT NULL DEFAULT '',
                    duration_ms INTEGER NOT NULL DEFAULT 0,
                    created_at  INTEGER NOT NULL DEFAULT 0
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_coupon_records_date ON coupon_records(claim_date)");
        // 媒体 provider 多实例（PLAN-MEDIA-UI R1）：一行一实例，type 决定实现类（工厂产物）。
        // 事实源在 DB；yml/env 仅首启迁移默认值（media_env_migrated 标记，置位后 env 不再生效）
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS media_providers (
                    id          TEXT PRIMARY KEY,             -- 用户可读实例 id（如 sensenova-2）
                    type        TEXT NOT NULL,                -- 厂商类型：sensenova（预留 dall-e/wanx）
                    name        TEXT NOT NULL,                -- 展示名
                    enabled     INTEGER NOT NULL DEFAULT 1,
                    priority    INTEGER NOT NULL DEFAULT 100, -- 数字越小越优先（default 为空时生效）
                    endpoint    TEXT,
                    api_key     TEXT,
                    model       TEXT,
                    params_json TEXT,                         -- 厂商私有参数（size 等）JSON
                    created_at  INTEGER NOT NULL DEFAULT 0,
                    updated_at  INTEGER NOT NULL DEFAULT 0
                )""");
        // 领券码列（v1.4 Java 原生执行引擎：当日码复用与查询接口都靠它；旧库补列幂等）
        addColumnIfMissing(jdbc, "ALTER TABLE coupon_records ADD COLUMN redeem_code TEXT NOT NULL DEFAULT ''");
        // 旧表补列（已有库升级）：只有「列已存在」可忽略，其余（磁盘满/库锁）必须留痕
        addColumnIfMissing(jdbc, "ALTER TABLE model_providers ADD COLUMN streaming INTEGER NOT NULL DEFAULT 1");
        // HQAI 双凭证入 DB（PLAN-MEDIA-UI R3）：hqai 协议档案自带 keyId/secretKey，删 env 后不再依赖
        addColumnIfMissing(jdbc, "ALTER TABLE model_providers ADD COLUMN key_id TEXT");
        addColumnIfMissing(jdbc, "ALTER TABLE model_providers ADD COLUMN secret_key TEXT");
        addColumnIfMissing(jdbc, "ALTER TABLE model_providers ADD COLUMN reasoning INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(jdbc, "ALTER TABLE model_providers ADD COLUMN context_window INTEGER");
        addColumnIfMissing(jdbc, "ALTER TABLE model_providers ADD COLUMN vision INTEGER");
        // 图片直注开关（echo 探针分诊结论）：1=ImageContent 直注，0/缺省=路径标签 + loadImage 工具
        addColumnIfMissing(jdbc, "ALTER TABLE model_providers"
                + " ADD COLUMN vision_passthrough INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(jdbc, "ALTER TABLE model_providers ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1");
        // 旧库补列：标题来源（单向升级：auto → semantic，用户重命名 user 最高）
        addColumnIfMissing(jdbc, "ALTER TABLE sessions ADD COLUMN title_source TEXT NOT NULL DEFAULT 'auto'");
        // 旧库补列：会话归属项目（NULL=未分组）；索引依赖该列，必须在补列之后建
        addColumnIfMissing(jdbc, "ALTER TABLE sessions ADD COLUMN project_id TEXT");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_sessions_project ON sessions(project_id)");
        // 旧库补列：会话归档标志（1=已归档，列表隐藏可恢复；「删除」语义全面改为「归档」）
        addColumnIfMissing(jdbc, "ALTER TABLE sessions ADD COLUMN archived INTEGER NOT NULL DEFAULT 0");
        // 旧库补列：会话置顶标志（1=置顶，侧栏置顶分区展示；仅未归档会话可置顶，归档即清）
        addColumnIfMissing(jdbc, "ALTER TABLE sessions ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0");
        // 旧库补列：项目归档标志（1=已归档；「删除项目」语义改为「归档」，可恢复）
        addColumnIfMissing(jdbc, "ALTER TABLE projects ADD COLUMN archived INTEGER NOT NULL DEFAULT 0");
        // 旧库补列：项目多目录（JSON 数组；旧 dir 列保留为主目录兼容读）
        addColumnIfMissing(jdbc, "ALTER TABLE projects ADD COLUMN dirs_json TEXT");
        // 旧库补列：仓库信任门（1=注入约定/记忆/教训；0=只注 README 降权+提示行。默认 1=存量与新项目零感知）
        addColumnIfMissing(jdbc, "ALTER TABLE projects ADD COLUMN trusted INTEGER NOT NULL DEFAULT 1");
        // 定时任务（PLAN-CAPABILITY-UPGRADES 一）：schedule_spec 形如 cron:<5字段> / interval:<秒> / date:<ISO8601>
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS cron_jobs (
                    id          TEXT PRIMARY KEY,             -- 用户可读 id（cj-<ts>-<seq>）
                    name        TEXT NOT NULL,                -- 任务名（≤80 字，cron 名可作会话标题）
                    schedule_spec TEXT NOT NULL,              -- 触发描述（cron:/interval:/date: 三式）
                    session_id  TEXT NOT NULL,                -- 绑定会话（任务只能绑创建时的会话）
                    prompt      TEXT NOT NULL,                -- ≤2000 字：TEXT 型=推送文案；AGENT 型=本轮指令
                    task_type   TEXT NOT NULL DEFAULT 'TEXT', -- TEXT=直推不烧 token / AGENT=每轮真跑 LLM
                    model_id    TEXT,                         -- 可选档案 id（NULL=会话默认）
                    enabled     INTEGER NOT NULL DEFAULT 1,
                    last_run_at INTEGER NOT NULL DEFAULT 0,
                    last_status TEXT NOT NULL DEFAULT '',     -- ok / error / missed
                    last_error  TEXT NOT NULL DEFAULT '',
                    created_at  INTEGER NOT NULL DEFAULT 0
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_cron_jobs_session ON cron_jobs(session_id)");
        // 用量统计（PLAN-USAGE-STATS）：LLM 每跳调用与工具执行两维度，环形修剪（LlmUsageStatsStore）
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS llm_call_stats (
                    id               INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts               INTEGER NOT NULL,     -- 完成时刻 epoch ms
                    profile_id       TEXT,                 -- 模型档案 id
                    provider         TEXT,                 -- 提供商名（档案 providerName）
                    protocol         TEXT,                 -- openai/anthropic/hqai
                    model            TEXT,                 -- 模型名
                    thinking_enabled INTEGER NOT NULL DEFAULT 0, -- 思考开/关（effort=none 关；空=按档案能力）
                    reasoning_effort TEXT,                 -- none/minimal/low/medium/high（NULL=模型默认）
                    duration_ms      INTEGER NOT NULL DEFAULT 0,
                    input_tokens     INTEGER,
                    output_tokens    INTEGER,
                    cached_tokens    INTEGER,              -- OpenAI cachedTokens / Anthropic cacheReadInputTokens
                    reasoning_tokens INTEGER,              -- OpenAI outputTokensDetails.reasoningTokens
                    total_tokens     INTEGER,
                    success          INTEGER NOT NULL DEFAULT 1,
                    error            TEXT,
                    session_id       TEXT,                 -- 会话归属（PLAN-DURABLE-IMPROVEMENTS P1-6；历史行 NULL 保留不迁移）
                    turn_id          TEXT                  -- 回合归属（agent_turns.id；无活跃回合/旁路调用 NULL）
                )""");
        // 老库幂等补列必须在建索引之前——表已存在时 CREATE TABLE IF NOT EXISTS 不补列，
        // 先建索引会在缺列的旧表上直接炸（no such column: session_id）。
        addColumnIfMissing(jdbc, "ALTER TABLE llm_call_stats ADD COLUMN session_id TEXT");
        addColumnIfMissing(jdbc, "ALTER TABLE llm_call_stats ADD COLUMN turn_id TEXT");
        addColumnIfMissing(jdbc, "ALTER TABLE llm_call_stats ADD COLUMN trace_id TEXT");
        addColumnIfMissing(jdbc, "ALTER TABLE llm_call_stats ADD COLUMN request_id TEXT");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_llm_stats_ts ON llm_call_stats(ts)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_llm_stats_model ON llm_call_stats(model)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_llm_stats_session ON llm_call_stats(session_id)");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS tool_call_stats (
                    id          INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts          INTEGER NOT NULL,           -- 完成时刻 epoch ms（执行结束落库时取，与 duration_ms 语义对齐）
                    session_id  TEXT,
                    tool_name   TEXT NOT NULL,
                    mcp_server  TEXT,                       -- NULL=内置工具
                    duration_ms INTEGER,
                    success     INTEGER NOT NULL DEFAULT 1,
                    error       TEXT
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_tool_stats_ts ON tool_call_stats(ts)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_tool_stats_name ON tool_call_stats(tool_name)");
        initLessonPipelineTables(jdbc);
        // A2A 任务表（PLAN-A2A）：主键即 A2A taskId，session_id 映射 HiMate 会话（= contextId）。
        initA2aTasksTable(jdbc);
        initA2aPeersTable(jdbc);
        // 对话主题轨迹（PLAN-TOPIC-TIMELINE）：每轮收尾判漂移，漂移才起新行；只记新数据不补历史
        initSessionTopicsTable(jdbc);
        // 模型提供商实体（2026-12-09）：凭证收归提供商，模型档案通过 provider_id 挂靠
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS llm_providers (
                    id          TEXT PRIMARY KEY,
                    name        TEXT NOT NULL,
                    protocol    TEXT NOT NULL,
                    base_url    TEXT,
                    api_key     TEXT,
                    key_id      TEXT,
                    secret_key  TEXT,
                    color       TEXT,
                    created_at  INTEGER NOT NULL DEFAULT 0,
                    updated_at  INTEGER NOT NULL DEFAULT 0
                )""");
        addColumnIfMissing(jdbc, "ALTER TABLE model_providers ADD COLUMN provider_id TEXT");
                // 一次性迁移：上一版把 vision 建成 NOT NULL DEFAULT 0，存量档案全被当成「不支持」。
        // SQLite 不能改列约束（NOT NULL 无法通过 UPDATE 置空），只能重建表：
        // 重建时把历史 0 映射成 NULL（未标注 = 按支持处理），用户显式关闭的档案无需保留
        // （该列是上一版才引入，历史 0 全部是默认值）。
        try {
            normalizeVisionColumn(jdbc);
        } catch (Exception e) {
            // 迁移失败不能阻断启动，但要留下痕迹，避免又变成静默问题
            log.warn("vision 列迁移跳过: {}", e.getMessage());
        }
        // 旧版 JSON 数组存 app_config(model_profiles) 的迁移：一条档案一行
        migrateModelProfilesJson(jdbc);
        // 存量无主档案按指纹自动建提供商（幂等；必须排在 JSON 迁移之后，接住刚入表的行）
        try {
            top.dddpeter.himate.db.ModelProviderStore.migrateOrphanProfiles(jdbc);
        } catch (Exception e) {
            // 迁移失败不能阻断启动，下次启动会重试（provider_id 为空的行就是待迁移标记）
            log.warn("模型提供商自动迁移跳过: {}", e.getMessage());
        }
    }

    /** 补列：仅「duplicate column」视为正常（已有库），其余异常记 warn 留痕。 */
    private static void addColumnIfMissing(JdbcTemplate jdbc, String sql) {
        try {
            jdbc.execute(sql);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
            if (msg.contains("duplicate column")) {
                return;
            }
            log.warn("补列失败（继续启动）: sql={} error={}", sql, e.getMessage());
        }
    }

    /**
     * 确保 {@code model_providers.vision} 可为 NULL（NULL = 未标注 = 按支持读图处理）。
     *
     * <p>上一版把该列建成 {@code NOT NULL DEFAULT 0}，SQLite 又不支持改列约束，
     * 所以这里检测到 NOT NULL 就重建表：新建同结构表 → 复制数据（vision 0 转 NULL）→ 换名。
     * 幂等：列已是可空时直接返回。
     */
    private static void normalizeVisionColumn(JdbcTemplate jdbc) {
        boolean notNull = false;
        boolean hasColumn = false;
        for (var col : jdbc.queryForList("PRAGMA table_info(model_providers)")) {
            if ("vision".equalsIgnoreCase(String.valueOf(col.get("name")))) {
                hasColumn = true;
                Object nn = col.get("notnull");
                notNull = nn != null && ((Number) nn).intValue() != 0;
            }
        }
        if (!hasColumn || !notNull) {
            return;
        }
        // 整段重建放进同一事务：任一步失败（磁盘满/库锁）整体回滚，原表保持完整。
        // 否则可能留下 model_providers_legacy 存在、model_providers 缺失或半套的状态，
        // 下次启动 PRAGMA 查不到列又不会自动修复。
        int[] copied = {0};
        jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) con -> {
            boolean autoCommit = con.getAutoCommit();
            con.setAutoCommit(false);
            try (Statement st = con.createStatement()) {
                st.execute("ALTER TABLE model_providers RENAME TO model_providers_legacy");
                st.execute("""
                        CREATE TABLE model_providers (
                            id          TEXT PRIMARY KEY,
                            name        TEXT NOT NULL,
                            protocol    TEXT NOT NULL,
                            base_url    TEXT,
                            api_key     TEXT,
                            key_id      TEXT,
                            secret_key  TEXT,
                            model       TEXT,
                            max_tokens  INTEGER,
                            streaming   INTEGER NOT NULL DEFAULT 1,
                            reasoning   INTEGER NOT NULL DEFAULT 0,
                            vision      INTEGER,
                            enabled     INTEGER NOT NULL DEFAULT 1,
                            context_window INTEGER,
                            provider_id TEXT,
                            created_at  INTEGER NOT NULL DEFAULT 0,
                            updated_at  INTEGER NOT NULL DEFAULT 0
                        )""");
                copied[0] = st.executeUpdate("""
                        INSERT INTO model_providers
                            (id, name, protocol, base_url, api_key, key_id, secret_key, model, max_tokens, streaming,
                             reasoning, vision, enabled, context_window, provider_id, created_at, updated_at)
                        SELECT id, name, protocol, base_url, api_key, key_id, secret_key, model, max_tokens, streaming,
                               reasoning,
                               CASE WHEN vision = 0 THEN NULL ELSE vision END,
                               enabled, context_window, provider_id, created_at, updated_at
                        FROM model_providers_legacy""");
                st.execute("DROP TABLE model_providers_legacy");
                con.commit();
                return null;
            } catch (Exception e) {
                con.rollback();
                throw e;
            } finally {
                con.setAutoCommit(autoCommit);
            }
        });
        log.info("vision 列已改为可空（迁移 {} 条档案，历史 0 归为未标注）", copied[0]);
    }

    /** 把 app_config.model_profiles（JSON 数组）迁入 model_providers 表（幂等，迁完删除 KV）。 */
    private static void migrateModelProfilesJson(JdbcTemplate jdbc) {
        var rows = jdbc.queryForList("SELECT value FROM app_config WHERE key = 'model_profiles'");
        if (rows.isEmpty()) {
            return;
        }
        String raw = String.valueOf(rows.get(0).get("value"));
        try {
            com.fasterxml.jackson.databind.JsonNode arr =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw);
            long now = System.currentTimeMillis();
            if (arr.isArray()) {
                for (com.fasterxml.jackson.databind.JsonNode n : arr) {
                    String id = text(n, "id");
                    if (id == null || jdbc.queryForObject(
                            "SELECT COUNT(*) FROM model_providers WHERE id = ?", Integer.class, id) > 0) {
                        continue;
                    }
                    jdbc.update("""
                            INSERT INTO model_providers (id, name, protocol, base_url, api_key, model, max_tokens,
                            created_at, updated_at)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                            id,
                            text(n, "name") == null ? id : text(n, "name"),
                            text(n, "protocol") == null ? "openai" : text(n, "protocol"),
                            text(n, "baseUrl"),
                            text(n, "apiKey"),
                            text(n, "model"),
                            n.hasNonNull("maxTokens") ? n.get("maxTokens").asInt() : null,
                            now, now);
                }
            }
            jdbc.update("DELETE FROM app_config WHERE key = 'model_profiles'");
            log.info("model_profiles JSON → model_providers 表迁移完成");
        } catch (Exception e) {
            log.warn("model_profiles JSON 迁移失败（保留原 KV，不影响启动）: {}", e.getMessage());
        }
    }

    private static String text(com.fasterxml.jackson.databind.JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asText() : null;
    }

    /** 教训管道建段（PLAN-LESSON-PIPELINE）：观察捕获 + 蒸馏候选两张表。 */
    private static void initLessonPipelineTables(JdbcTemplate jdbc) {
        // 教训观察（阶段 1）：零 LLM 捕获工具报错/用户纠正/测试红信号，30 天清理，蒸馏阶段按 session 消费。
        // 配对语义在原错误行上打 resolved 标志（不补 RESOLVED 行）。
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS observations (
                    id          INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts          INTEGER NOT NULL,           -- 捕获时刻 epoch ms
                    session_id  TEXT,
                    turn_id     TEXT,                       -- 阶段 1 暂 NULL（装饰链只见 sessionId；阶段 2 蒸馏从 agent_turns 关联）
                    kind        TEXT NOT NULL,              -- TOOL_ERROR / USER_CORRECTION / TEST_SIGNAL
                    tool_name   TEXT,                       -- 工具相关观察填工具名；USER_CORRECTION 为 NULL
                    signature   TEXT,                       -- 工具名+归一参数（RESOLVED 配对键）
                    payload_json TEXT NOT NULL,             -- 上下文 JSON（错误类别/摘要/关键参数）
                    resolved    INTEGER NOT NULL DEFAULT 0, -- 1=同签名后续成功（错误→修复对，蒸馏原材料）
                    pair_ts     INTEGER                     -- 配对时刻（resolved=1 时有值）
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_observations_ts ON observations(ts)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_observations_session ON observations(session_id, ts)");
        // 教训候选（阶段 2）：收尾蒸馏产出 0-3 条候选等用户确认（阶段 3 确认卡）
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS lessons_pending (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, session_id TEXT NOT NULL,
                    turn_id TEXT, scope TEXT NOT NULL, title TEXT NOT NULL, body TEXT NOT NULL,
                    confidence REAL, source_json TEXT, status TEXT NOT NULL DEFAULT 'PENDING'
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_lessons_pending_session ON lessons_pending(session_id, status)");
    }

    /** A2A 任务表建段（PLAN-A2A）：主键即 A2A taskId，session_id 映射 HiMate 会话（= contextId）。 */
    private static void initA2aTasksTable(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS a2a_tasks (
                    id          TEXT PRIMARY KEY,
                    session_id  TEXT NOT NULL,
                    state       TEXT NOT NULL,
                    created_at  INTEGER NOT NULL,
                    updated_at  INTEGER NOT NULL,
                    last_text   TEXT,
                    error       TEXT
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_a2a_tasks_session ON a2a_tasks(session_id)");
        // PLAN-A2A-V1 #10：任务归属键（peer 名 / user:<sub>）；旧库幂等补列，历史行归空池
        addColumnIfMissing(jdbc, "ALTER TABLE a2a_tasks ADD COLUMN owner_peer TEXT NOT NULL DEFAULT ''");
        // PLAN-A2A-V1 #17：看门狗按 state+updated_at 扫孤儿，补索引防全表扫
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_a2a_tasks_state_updated ON a2a_tasks(state, updated_at)");
    }

    /** A2A 对端表建段（PLAN-A2A-V1 #9/#15）：入站 peer 凭证（只存 hash）与出站对端配置分表。 */
    private static void initA2aPeersTable(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS a2a_peers (
                    name              TEXT PRIMARY KEY,
                    token_hash        TEXT NOT NULL,
                    enabled           INTEGER NOT NULL DEFAULT 1,
                    rate_limit_per_min INTEGER NOT NULL DEFAULT 60,
                    created_at        INTEGER NOT NULL,
                    last_used_at      INTEGER
                )""");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS a2a_outbound_peers (
                    name         TEXT PRIMARY KEY,
                    url          TEXT NOT NULL,
                    token        TEXT,
                    tenant       TEXT,
                    enabled      INTEGER NOT NULL DEFAULT 1,
                    capabilities TEXT,
                    created_at   INTEGER NOT NULL
                )""");
    }

    /** 对话主题轨迹建段：一行=一段主题（会话内 seq 递增），新主题才起新行。 */
    private static void initSessionTopicsTable(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS session_topics (
                    session_id TEXT    NOT NULL,
                    seq        INTEGER NOT NULL,              -- 会话内递增（1 起）
                    label      TEXT    NOT NULL,              -- 主题名（≤24 字，LLM 产出后钳制）
                    start_turn INTEGER NOT NULL,              -- 起始回合号（会话内第几轮用户消息，1 起）
                    end_turn   INTEGER NOT NULL,              -- 当前覆盖到的回合号；同主题延续时更新
                    start_at   INTEGER NOT NULL DEFAULT 0,    -- 起始时刻 epoch ms
                    end_at     INTEGER NOT NULL DEFAULT 0,    -- 最近一次覆盖时刻 epoch ms
                    PRIMARY KEY (session_id, seq)
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_session_topics_session"
                + " ON session_topics(session_id, seq)");
    }

    /** todos 表建段（PLAN-TASK-RAIL 批次化）：五列时间/批次字段 + 旧库幂等迁移 + 批次查询索引。 */
    private static void initTodosTable(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS todos (
                    session_id TEXT NOT NULL,
                    seq        INTEGER NOT NULL,                -- 会话内顺序（全局递增，不再批内 1..n）
                    content    TEXT NOT NULL,
                    status     TEXT NOT NULL DEFAULT 'pending', -- pending / in_progress / completed
                    priority   TEXT,                            -- high / medium / low（可空）
                    batch_id   TEXT,                            -- 批次号（UUID，NULL=旧批化迁移前数据）
                    id         TEXT,                            -- 稳定任务 id（UUID）
                    started_at INTEGER,                         -- 首次 in_progress 时刻
                    ended_at   INTEGER,                         -- 首次 completed 时刻
                    removed_at INTEGER,                         -- 未完成即被新清单剔除的标记
                    closed_at  INTEGER,                         -- 批次封闭时刻（冗余存行上）
                    updated_at INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (session_id, seq)
                )""");
        // 旧库补列幂等迁移
        addColumnIfMissing(jdbc, "ALTER TABLE todos ADD COLUMN batch_id TEXT");
        addColumnIfMissing(jdbc, "ALTER TABLE todos ADD COLUMN id TEXT");
        addColumnIfMissing(jdbc, "ALTER TABLE todos ADD COLUMN started_at INTEGER");
        addColumnIfMissing(jdbc, "ALTER TABLE todos ADD COLUMN ended_at INTEGER");
        addColumnIfMissing(jdbc, "ALTER TABLE todos ADD COLUMN removed_at INTEGER");
        addColumnIfMissing(jdbc, "ALTER TABLE todos ADD COLUMN closed_at INTEGER");
        // 批次查询索引：GET /todos 按 (session_id, closed_at, seq) 分组排序
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_todos_batch"
                + " ON todos(session_id, closed_at, seq)");
    }
}
