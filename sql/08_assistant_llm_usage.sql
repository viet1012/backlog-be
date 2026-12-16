/* =====================================================================
   Token và chi phí từng lần gọi Claude API của trợ lý AI
   Ghi bởi BE (core/llm/claude/ClaudeUsageRepository), 1 dòng = 1 lần gọi POST /v1/messages.
   1 câu hỏi có gọi tool = nhiều dòng.

   Dùng để theo dõi chi phí và chặn ngân sách ngày (assistant.claude.daily-budget-usd).
   KHÔNG lưu câu hỏi, câu trả lời, mã nhân viên: phần đó chỉ nằm ở claude.audit_log (IT Infra quản lý,
   chỉ dùng làm bằng chứng audit). AuditLogId = LogId của bảng đó, để IT đối chiếu khi cần.

   Tài khoản datasource chính của BE cần quyền SELECT, INSERT trên bảng này.
   ===================================================================== */
USE [KVH];
GO

IF OBJECT_ID(N'dbo.F2_ProductionControl_AssistantLlmUsage', N'U') IS NULL
CREATE TABLE dbo.F2_ProductionControl_AssistantLlmUsage (
    Id               BIGINT IDENTITY(1,1) NOT NULL,
    CreatedAt        DATETIME2(0)   NOT NULL CONSTRAINT DF_F2_ProductionControl_AssistantLlmUsage_CreatedAt DEFAULT SYSDATETIME(),
    AuditLogId       BIGINT         NULL,
    Model            VARCHAR(50)    NOT NULL,
    ScreenKey        VARCHAR(50)    NOT NULL,
    Intent           VARCHAR(50)    NULL,       -- loại câu hỏi (AnswerGuide.intent); NULL = không phân loại
    InputTokens      INT            NULL,       -- usage.input_tokens, KHÔNG gồm 2 cột cache bên dưới
    CacheReadTokens  INT            NULL,       -- usage.cache_read_input_tokens
    CacheWriteTokens INT            NULL,       -- usage.cache_creation_input_tokens
    OutputTokens     INT            NULL,       -- usage.output_tokens, gồm cả token suy luận
    CostUsd          DECIMAL(12, 6) NULL,       -- ước tính theo assistant.claude.price.*; NULL = lần gọi lỗi
    DurationMs       INT            NULL,
    Status           VARCHAR(10)    NOT NULL,   -- OK | ERROR
    CONSTRAINT PK_F2_ProductionControl_AssistantLlmUsage PRIMARY KEY CLUSTERED (Id),
    CONSTRAINT CK_F2_ProductionControl_AssistantLlmUsage_Status CHECK (Status IN ('OK', 'ERROR'))
);
GO

IF NOT EXISTS (SELECT 1 FROM sys.indexes
               WHERE name = N'IX_F2_ProductionControl_AssistantLlmUsage_CreatedAt' AND object_id = OBJECT_ID(N'dbo.F2_ProductionControl_AssistantLlmUsage'))
CREATE INDEX IX_F2_ProductionControl_AssistantLlmUsage_CreatedAt ON dbo.F2_ProductionControl_AssistantLlmUsage (CreatedAt) INCLUDE (CostUsd);
GO

/* ---- Xem chi phí theo ngày ----
SELECT CAST(CreatedAt AS DATE) AS Ngay, Model, COUNT(*) AS SoLanGoi,
       SUM(InputTokens) AS InputTokens, SUM(CacheReadTokens) AS CacheRead, SUM(CacheWriteTokens) AS CacheWrite,
       SUM(OutputTokens) AS OutputTokens, SUM(CostUsd) AS CostUsd,
       SUM(CASE WHEN Status = 'ERROR' THEN 1 ELSE 0 END) AS SoLoi
FROM dbo.F2_ProductionControl_AssistantLlmUsage
WHERE CreatedAt >= DATEFROMPARTS(YEAR(GETDATE()), MONTH(GETDATE()), 1)
GROUP BY CAST(CreatedAt AS DATE), Model
ORDER BY Ngay DESC;

---- Loại câu hỏi tốn nhiều nhất ----
SELECT Intent, COUNT(*) AS SoLanGoi, SUM(CostUsd) AS CostUsd, AVG(DurationMs) AS AvgMs
FROM dbo.F2_ProductionControl_AssistantLlmUsage
WHERE CreatedAt >= DATEADD(DAY, -30, SYSDATETIME())
GROUP BY Intent
ORDER BY CostUsd DESC;
*/
