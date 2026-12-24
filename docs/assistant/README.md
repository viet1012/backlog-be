# Trợ lý AI (assistant) – backlog-be

Tài liệu kỹ thuật cho module trợ lý AI (mascot) trả lời câu hỏi theo màn hình FE. Hiện có: Cost Monitoring.
Quy ước ngắn cho AI coding agent: [CLAUDE.md](../../CLAUDE.md).

## Mục lục

1. [Tổng quan](#1-tổng-quan)
2. [Hạ tầng LLM](#2-hạ-tầng-llm)
3. [Cấu trúc thư mục](#3-cấu-trúc-thư-mục)
4. [Cách AI "biết" dữ liệu](#4-cách-ai-biết-dữ-liệu)
5. [Cost Monitoring](#5-cost-monitoring)
6. [API](#6-api)
7. [Hậu xử lý câu trả lời](#7-hậu-xử-lý-câu-trả-lời)
8. [Hướng dẫn thêm màn hình mới](#8-hướng-dẫn-thêm-màn-hình-mới)
9. [Sửa hành vi AI không cần sửa code](#9-sửa-hành-vi-ai-không-cần-sửa-code)
10. [Kiểm tra chất lượng](#10-kiểm-tra-chất-lượng)
11. [Giới hạn hiện tại](#11-giới-hạn-hiện-tại)
12. [Lịch sử thay đổi](#12-lịch-sử-thay-đổi)

---

## 1. Tổng quan

- FE gửi câu hỏi kèm `screenKey` (màn hình đang mở) và tham số màn hình. BE dựng context từ dữ liệu thật,
  gọi LLM nội bộ (LM Studio, API OpenAI-compatible) có tool calling, hậu xử lý rồi trả câu trả lời.
- Tách **lõi** (`assistant/core`, không chứa từ khóa nghiệp vụ) và **màn hình** (`assistant/screens/*` +
  `resources/assistant/screens/{screenKey}`). Màn hình đăng ký qua interface `ScreenModule`; `ScreenRegistry` tự gom các bean.
- Kết luận (vượt / trong target, tiến độ, dự báo, rủi ro…) **tính bằng code** (lớp `*Assessment`), model chỉ diễn đạt lại.
  Kết quả tool dạng `Nhãn=giá trị`, nhãn theo ngôn ngữ, không lộ mã nội bộ.
- Ngôn ngữ trả lời: `vi` (mặc định) hoặc `en`.
- Câu hỏi model nhỏ hay trả lời sai dù đã có dữ liệu: màn hình trả `AnswerGuide` (`ScreenModule.answerGuide`) –
  khối kết luận code tính sẵn, đặt cuối user message ngay trước "Câu hỏi:", và cờ `toolsSufficient`: nếu mọi tool
  pre-fetch ra kết quả thì gọi LLM với `tool_choice: "none"` (vẫn gửi tools để giữ prefix KV cache). Server vẫn trả
  `tool_calls` thì không chạy; content rỗng thì gọi lại 1 lần không gửi tools. Bỏ qua khi câu hỏi nhắc tháng khác
  tháng đang xem. (LM Studio có tôn trọng `tool_choice: "none"` với gpt-oss hay không: cần xác nhận qua audit log.)
- **Câu trả lời template (không gọi LLM)**: với loại câu hỏi mà kết luận tính sẵn đã trả lời trọn, màn hình trả thêm
  `AnswerGuide.directAnswer` (markdown do code render) + `suggestions`. `assistant.template-answers.enabled = true`
  (mặc định) → `ChatOrchestrator` trả luôn câu này (qua `AnswerPostProcessor`), không dựng context, không pre-fetch,
  không gọi LLM, không giữ suất `LlmConcurrencyLimiter`; audit `answerSource = "template"`, `llmCallCount = 0`.
  Lý do: gpt-oss-20b (low) vẫn trả lời "không có bất thường" dù khối KẾT LUẬN ghi 4 khung dự báo vượt.
  Các câu hỏi khác (nguyên nhân, khái niệm, vật tư, theo ngày…) giữ luồng LLM.
- **Claude API (tùy chọn, mặc định tắt)**: khi bật, câu hỏi cần LLM được gửi cho Claude thay LM Studio; không gọi được thì
  tự về LM Studio. Xem [mục 2 – Claude API](#claude-api).

```mermaid
flowchart TD
    FE[FE mascot] -->|POST /api/assistant/chat| C[AssistantController<br/>rate limit theo IP]
    C --> O[ChatOrchestrator]
    O --> V[Validate request]
    V --> AG[QuestionMonthDetector<br/>+ ScreenModule.answerGuide<br/>khối KẾT LUẬN, tool_choice, directAnswer]
    AG -->|directAnswer + template-answers.enabled<br/>không gọi LLM| PP
    AG --> CTX[ScreenModule.buildContext<br/>Dữ liệu hiện tại]
    CTX --> M[Context rút gọn tháng được hỏi]
    M --> PF[PrefetchRule<br/>chạy tool trước]
    PF --> P[PromptBuilder<br/>CORE_RULES + rules.md + common.md + knowledge.md + context + kết luận]
    P --> CL{ClaudeProvider.open?}
    CL -->|được phép| CC[ClaudeConversation → Claude API<br/>audit START / END, F2_ProductionControl_AssistantLlmUsage]
    CC -->|lỗi / bị từ chối| L
    CC -->|content| PP
    CL -->|không| L[OpenAiCompatibleClient → LM Studio]
    L -->|tool_calls, tối đa 3 vòng| T[AssistantTool của màn hình<br/>ToolMonthScope]
    T --> L
    L -->|content| PP[AnswerPostProcessor<br/>codes.json, dấu thập phân]
    PP -->|answer, sources, answeredMonth, suggestions| FE
    FE -->|GET /api/assistant/suggestions| S[SuggestionEngine<br/>suggestions.json + điều kiện động]
```

## 2. Hạ tầng LLM

**LM Studio** (máy chủ nội bộ, API OpenAI-compatible, không dùng API key):

| Thiết lập | Giá trị | Ghi chú |
|---|---|---|
| Model | `openai/gpt-oss-20b` | Mặc định trong `AssistantProperties` |
| Context Length | 16384 | Prompt + lịch sử + kết quả tool + câu trả lời phải nằm trong giới hạn này |
| Idle TTL | (cần xác nhận) | Model bị unload khi rảnh lâu → lần gọi đầu chậm hơn |
| Parallel | (cần xác nhận) | Nên ≥ `assistant.llm.max-concurrent` để các câu hỏi đồng thời không phải xếp hàng trong LM Studio |

**Cấu hình `assistant.*`** (`application.properties`, lớp `AssistantProperties`). Khi sửa, chỉ thay đúng dòng `assistant.*`.

| Key | Ý nghĩa |
|---|---|
| `assistant.name` | Tên mascot (mặc định / trống → `Anh Vê`). Thay placeholder `{{assistantName}}` trong `common.md`, `knowledge.md`, `rules.md` khi khởi động; FE lấy qua `GET /api/assistant/config`. Ký tự có dấu viết `\uXXXX` (vd `Anh Vê`) |
| `assistant.llm.base-url` | URL API OpenAI-compatible, không có `/` cuối |
| `assistant.llm.model` | Tên model trên LM Studio |
| `assistant.llm.timeout-seconds` | Timeout đọc mỗi lần gọi LLM (mặc định 180; connect cố định 5 giây) |
| `assistant.llm.max-tokens` | Số token tối đa của câu trả lời, gồm cả token reasoning (mặc định 3000) |
| `assistant.llm.temperature` | Mặc định 0.2 |
| `assistant.llm.max-concurrent` | Số câu hỏi xử lý đồng thời (mặc định 4); vượt → 503 `LLM_BUSY` |
| `assistant.llm.reasoning-effort` | Có giá trị thì gửi `reasoning_effort`; trống (mặc định) → dùng dòng `Reasoning:` trong prompt |
| `assistant.llm.prompt-token-warn` | Prompt ước tính (trước khi gọi) hoặc `promptTokens` thực tế (mỗi lần gọi) vượt mức này → log WARN kèm `screenKey`, `intent` (mặc định 13000; Context Length model 16384) |
| `assistant.llm.chars-per-token` | Tỷ lệ ký tự / token để ước tính prompt (mặc định 3.0; chưa gồm mô tả tool) – hiệu chỉnh theo audit `promptChars` / `llmCalls[0].promptTokens` |
| `assistant.audit.enabled` | Ghi audit log JSONL cho `/api/assistant/chat` (mặc định `true`), xem [mục 10 – Audit log](#audit-log) |
| `assistant.audit.dir` | Thư mục file audit (mặc định `logs/assistant`, tương đối với thư mục chạy app) |
| `assistant.template-answers.enabled` | `true` (mặc định): câu hỏi có `AnswerGuide.directAnswer` trả câu trả lời template, không gọi LLM. `false`: mọi câu hỏi qua LLM (khối KẾT LUẬN vẫn chèn như trước) |

**Giới hạn khi chạy:**

- **Đồng thời**: `LlmConcurrencyLimiter` (Semaphore). Một câu hỏi giữ 1 suất cho cả vòng tool calling; đầy thì trả 503 ngay, không chờ.
- **Timeout tổng**: 170 giây cho một câu hỏi (mọi lần gọi LLM + tool). Còn dưới 1 giây thì dừng, trả 503 `LLM_ERROR`.
- **Rate limit**: `/chat` 10 request / 60 giây / IP (`remoteAddr`, không tin `X-Forwarded-For`), lưu trong bộ nhớ từng instance.
- **Tool calling**: tối đa 3 vòng.
- **Reasoning**: cố định `Reasoning: low` cho mọi câu hỏi (dòng này nằm cuối system prompt; đổi theo câu hỏi làm mất KV cache).
  Kết luận khó do code tính sẵn (`*Assessment`, `AnswerGuide`).
- **Prompt lớn**: ước tính (ký tự / `chars-per-token`) hoặc `promptTokens` thực tế > `prompt-token-warn` → log WARN
  `Assistant: prompt too large …` (không chặn request).
- **Ngân sách kết quả tool**: sau mỗi lần gọi có `tool_calls`, kết quả tool của vòng đó bị cắt thêm còn
  `(prompt-token-warn − promptTokens vừa rồi − 300) × chars-per-token / số tool` ký tự (tối thiểu 800 / tool, cắt ở cuối dòng)
  để lần gọi sau không vượt Context Length → log WARN `Assistant: tool results cut to prompt budget …`. Server không trả
  `promptTokens` → chỉ giới hạn theo `maxResultLength` như cũ.
- HTTP client ép HTTP/1.1, không streaming; chỉ lấy `message.content`, bỏ phần reasoning / `<think>`.

<a id="claude-api"></a>

### Claude API

Code: `core/llm/claude/` (SDK chính thức `com.anthropic:anthropic-java`). **Mặc định tắt** (`assistant.claude.enabled=false`).

**Khi nào gọi Claude** (`ClaudeProvider.open`, phải đủ mọi điều kiện, thiếu một thì dùng LM Studio như cũ):

1. `enabled=true` và đủ cấu hình. Thiếu key nào thì log ERROR lúc khởi động (chỉ ghi tên key).
2. `screenKey` có trong `assistant.claude.screen-keys`: dữ liệu màn hình đó được phép gửi ra ngoài công ty.
   Hiện chỉ có `cost-monitoring`. Thêm màn hình khác phải được chủ dữ liệu đồng ý trước.
3. Người dùng có token đăng nhập hợp lệ. Mã từ header `X-Employee-Id` (khi `auth.enforce=false`) không được chấp nhận vì giả được,
   audit sẽ ghi sai người. Eval ghi `SYSTEM:eval`.
4. Chi phí hôm nay chưa tới `daily-budget-usd`. Không đọc được bảng chi phí thì coi như hết ngân sách.
5. Claude không lỗi liên tiếp (mạch riêng, cùng ngưỡng `assistant.llm.circuit-*`).

Câu trả lời template vẫn không gọi LLM nào, không tốn token.

**Một lần gọi** (`ClaudeConversation.chat`), theo `07_Audit_Log_Guide`:

| Bước | Làm gì | Nếu lỗi |
|---|---|---|
| START | `EXEC claude.CLAUDE_LOG_START`: ghi toàn bộ text gửi đi (tool, system, hội thoại, kết quả tool) | **Không gọi Claude**, về LM Studio |
| Gọi API | `POST /v1/messages`, không tự thử lại (`maxRetries=0`) | END với `ERROR`, về LM Studio |
| END | `EXEC claude.CLAUDE_LOG_END` đúng 1 lần: câu trả lời, `usage.input_tokens`, `usage.output_tokens` | Log WARN kèm `logId`, vẫn trả lời người dùng (dòng audit còn `SENT`) |
| Chi phí | Thêm 1 dòng `[KVH].dbo.F2_ProductionControl_AssistantLlmUsage` | Log WARN; chi phí vẫn cộng vào ngân sách trong bộ nhớ |

- Một câu hỏi có gọi tool gồm nhiều lần gọi API, nên có nhiều dòng audit và nhiều dòng chi phí.
- Claude kết thúc bình thường (`stop`) nhưng content rỗng: hỏi lại đúng 1 lần, thêm câu yêu cầu viết câu trả lời (`Route.retryEmpty`; log `empty answer, ask again`).
  Lần này cũng là 1 lần gọi API riêng: có START / END và tính chi phí. Vẫn rỗng, bị từ chối hoặc hết `max_tokens` → về LM Studio.
- Khi về LM Studio, câu hỏi chạy lại từ prompt gốc. Claude được tối đa 90 giây, phần còn lại của 170 giây dành cho LM Studio.
- `claude.audit_log` chỉ làm bằng chứng audit: không dùng để debug, làm báo cáo, theo dõi nhân viên. Xem chi phí thì dùng
  `F2_ProductionControl_AssistantLlmUsage` (`sql/08_assistant_llm_usage.sql`, có sẵn câu truy vấn theo ngày / theo loại câu hỏi); bảng này không có
  câu hỏi, câu trả lời, mã nhân viên.
- `InputTokens` **không gồm** token đọc / ghi cache (2 cột riêng). `CostUsd` là ước tính theo `assistant.claude.price.*`;
  lần gọi timeout ghi `NULL` nhưng Anthropic có thể vẫn tính tiền. Số chính thức xem trên Claude Console.
- Claude từ chối trả lời (`stop_reason=refusal`): audit ghi `ERROR`, về LM Studio. Không bật fallback sang model Claude khác
  phía server, vì cột `Model` của audit ghi từ START sẽ sai.

| Key | Ý nghĩa |
|---|---|
| `assistant.claude.enabled` | Bật / tắt (mặc định `false`). Bật trên server bằng biến môi trường `ASSISTANT_CLAUDE_ENABLED=true` |
| `assistant.claude.api-key` | Lấy từ biến môi trường `ANTHROPIC_API_KEY`. Không ghi vào file |
| `assistant.claude.screen-keys` | Màn hình được phép gửi dữ liệu, cách nhau dấu phẩy |
| `assistant.claude.model` | Mặc định `claude-opus-5-5`. Đổi model thì đổi cả `price.*` |
| `assistant.claude.effort` | `low` (mặc định) / `medium` / `high` / `xhigh` / `max`: cao hơn thì suy luận kỹ hơn, chậm và tốn hơn |
| `assistant.claude.max-tokens` | Mặc định 16000, gồm cả token suy luận |
| `assistant.claude.timeout-seconds` | Timeout mỗi lần gọi (mặc định 60) |
| `assistant.claude.conversation-timeout-seconds` | Tổng thời gian Claude cho 1 câu hỏi (mặc định 90) |
| `assistant.claude.max-concurrent` | Số câu hỏi Claude xử lý đồng thời (mặc định 8), tách khỏi `assistant.llm.max-concurrent`; hàng đợi theo `assistant.llm.queue-timeout-seconds` / `max-queue` |
| `assistant.claude.cache-ttl` | Thời gian giữ cache prompt: `1h` (mặc định) hoặc `5m`. Mỗi lần đọc cache tính lại thời gian. `1h` rẻ hơn khi các câu hỏi thường cách nhau 5–60 phút |
| `assistant.claude.prompt-token-warn` | Như `assistant.llm.prompt-token-warn`, riêng cho Claude (mặc định 60000; prompt gốc thực tế 33k–43k) |
| `assistant.claude.chars-per-token` | Như `assistant.llm.chars-per-token`, riêng cho Claude (mặc định 1.5, đo từ audit 2026-12-16/17) |
| `assistant.claude.tool-result-max-chars` | Mỗi kết quả tool / pre-fetch gửi Claude được dài ít nhất bấy nhiêu ký tự (mặc định 8000), thay giới hạn riêng của tool (3000) đặt cho LM Studio. Về LM Studio thì cắt lại theo giới hạn của tool |
| `assistant.claude.daily-budget-usd` | USD / ngày, tổng cả app (mặc định trong code 5; `application.properties` đang đặt 15, người dùng nâng 2026-12-23); `0` = không giới hạn |
| `assistant.claude.price.input` / `output` / `cache-read` / `cache-write` / `cache-write-1h` | USD / 1 triệu token (`cache-write` = ghi cache 5 phút, `cache-write-1h` = ghi cache 1 giờ, mặc định 8) |
| `assistant.claude.workspace`, `assistant.claude.app-code` | `SPC-KVH`, `backlog-be-assistant` (tên app tự đặt, ghi vào cột `AppCode`) |
| `assistant.claude.audit-db.url` / `username` | DB chứa 2 procedure. Cổng 1433 và `trustServerCertificate=true`: cần xác nhận với IT Infra |
| `assistant.claude.audit-db.password` | Lấy từ biến môi trường `CLAUDE_AUDIT_DB_PASSWORD`. Không ghi vào file |

**Bật lần đầu:**

1. Bảng + 2 procedure trong `IT_PRD`: IT Infra đã tạo (2026-12-16). Cần mật khẩu `it_app_rw` từ IT Infra.
2. Chạy `sql/08_assistant_llm_usage.sql`; tài khoản DB chính của BE có quyền SELECT, INSERT trên bảng.
3. Server / container ra được `https://api.anthropic.com` và **JVM tin chứng chỉ** của đường ra đó. Mạng công ty có thể kiểm tra TLS
   bằng chứng chỉ riêng (trên máy dev đã gặp `PKIX path building failed` khi tải thư viện): Windows chạy JVM với
   `-Djavax.net.ssl.trustStoreType=Windows-ROOT`; container Linux thì import CA công ty vào truststore của JRE. Không tắt xác thực TLS.
4. Máy dev: điền `assistant.claude.enabled`, `api-key`, `audit-db.password` vào `config/application.properties` ở thư mục gốc repo
   (Spring Boot tự đọc khi chạy từ thư mục này; git bỏ qua, không nằm trong file jar).
   File mẫu: [application.properties.example](application.properties.example) – copy sang `config/` rồi mới điền, không điền vào file mẫu.
   Server: đặt 3 biến môi trường `ANTHROPIC_API_KEY`, `CLAUDE_AUDIT_DB_PASSWORD`, `ASSISTANT_CLAUDE_ENABLED=true`. Với Docker dùng
   `--env-file` trỏ tới file chỉ quản trị đọc được, không viết key vào file `.bat`.
5. Profile `dev`: chạy eval khi tắt và khi bật Claude, so kết quả rồi mới mở cho người dùng. Eval có Claude tốn tiền thật.

## 3. Cấu trúc thư mục

```
src/main/java/com/example/backlogbe/assistant/
├── core/
│   ├── api/          AssistantController, AssistantExceptionHandler, AssistantRateLimiter, dto/
│   ├── chat/         ChatOrchestrator (luồng chính)
│   ├── llm/          LlmClient, OpenAiCompatibleClient, LlmConcurrencyLimiter, LlmCircuitBreaker, các Llm*Exception
│   │   └── claude/   ClaudeProvider (điều kiện gọi), ClaudeConversation (1 câu hỏi), ClaudeAuditLog, ClaudeUsageRepository
│   ├── prompt/       PromptBuilder
│   ├── tool/         AssistantTool (interface tool)
│   ├── prefetch/     PrefetchRule (interface)
│   ├── postprocess/  AnswerPostProcessor
│   ├── suggestion/   SuggestionEngine, SuggestionCondition, SuggestionFile
│   ├── month/        QuestionMonthDetector, ToolMonthScope
│   ├── screen/       ScreenModule, ScreenRegistry, ParamSpec
│   ├── config/       AssistantProperties (assistant.name, assistant.llm.*)
│   └── eval/         AssistantEvalController, AssistantEvalService, EvalCase/Report/Result (profile dev)
└── screens/
    ├── costmonitoring/  CostMonitoringModule, ContextProvider, Assessment, Snapshot(+Loader), CmText,
    │                    5 tool, RatioTrendPrefetchRule, ExplainVariancePrefetchRule, DailySeriesPrefetchRule,
    │                    TopItemsPrefetchRule, AnswerGuide, AnswerTemplate, LookupAnswers (câu tra cứu template),
    │                    CostMonitoringQuestion (nhận diện khung trong câu hỏi), SuggestionConditions, ToolArgs,
    │                    dto/, repository/
    └── _template/       TemplateModule, TemplateContextProvider, ExampleTool (mẫu, không @Component)

src/main/resources/assistant/
├── core/common.md                 kiến thức chung, nối vào system prompt
└── screens/
    ├── <screenKey>/               vd cost-monitoring/: knowledge.md, rules.md, codes.json, suggestions.json, eval.json,
    │                              glossary-ja.json (không bắt buộc: từ tiếng Nhật → từ khóa tiếng Anh)
    └── _template/                 mẫu + README.md mô tả từng file (không bao giờ được đọc khi chạy)
```

## 4. Cách AI "biết" dữ liệu

- **Không fine-tune.** Model dùng nguyên bản; mọi hiểu biết về màn hình đến từ prompt và tool ở mỗi câu hỏi.
- **Prompt** (`PromptBuilder`), xếp để tận dụng KV cache (prefix cache) của LM Studio:
  - System = **phần cố định**, giống nhau byte-by-byte giữa các request cùng `screenKey` + `lang`:
    chỉ định ngôn ngữ + quy tắc chung (CORE_RULES trong code) + `rules.md` + `core/common.md` + `knowledge.md`
    + chỉ định ngôn ngữ, cuối cùng là dòng `Reasoning: low` (cố định). Template gpt-oss đặt mô tả tool
    ngay sau system nên tool cũng thuộc prefix cố định.
  - History.
  - User (cuối) = **phần động**: `Dữ liệu hiện tại:` + context màn hình (ngày, snapshot, ô đang xem, tháng được hỏi,
    kết quả pre-fetch) + `Câu hỏi:` + câu hỏi (+ câu nhắc; `vi` thêm "(Trả lời bằng tiếng Việt.)").
  - Không đưa giá trị đổi theo request (ngày giờ, số liệu) vào system; mô tả / schema tool phải cố định.
  - KV cache chỉ dùng lại khi request trước chạy trên cùng slot; LM Studio đặt Parallel > 1 thì mỗi slot có cache riêng (cần xác nhận cấu hình server).
- **Context**: `ScreenModule.buildContext(params, lang)` lấy số liệu đúng như màn hình FE đang hiển thị.
- **Assessment tính sẵn kết luận**: vd `CostMonitoringAssessment` tính tiến độ, dự báo, rủi ro, kịch bản cuối tháng
  và đưa vào context/tool dưới dạng nhãn ("Kết luận dự báo=…", "Rủi ro=…"). Model không phải tự so sánh số.
- **Tool calling**: model gọi tool khi cần chi tiết (theo ngày, top vật tư, tháng trước…). Kết quả tool được giới hạn độ dài
  (`AssistantTool.maxResultLength`). Tool đã chạy thành công được trả về trong `sources`.
- **Prefetch**: `PrefetchRule` chạy tool trước khi gọi LLM cho loại câu hỏi đã biết (model nhỏ hay quên gọi tool;
  tránh 1 lần gọi LLM chỉ để sinh tool call), kết quả nối vào cuối context. `matches(question, screenKey, params)`
  nhận params màn hình (vd ô đang mở). Không pre-fetch được thì thêm câu nhắc model tự gọi tool.
- **Hỏi tháng khác** (màn hình có `supportsMonthQuestions() = true`):
  - `QuestionMonthDetector` dò tháng trong câu hỏi ("tháng 10", "T10/2026", "2026-10", "october 2026"…).
    `MonthPlan` chọn tối đa 2 tháng khác tháng đang xem, trong 24 tháng gần nhất, không vượt tháng hiện tại.
  - Mỗi tháng đó được nối thêm context rút gọn (`buildCompactContext`).
  - Tool có tham số tùy chọn `month`; `ToolMonthScope` chỉ cho phép tháng đang xem hoặc tháng đã dựng context,
    params đổi qua `ScreenModule.paramsForMonth`. Tháng khác → lỗi `invalid_argument` trả cho model.
  - Response có `answeredMonth` khi câu trả lời dùng dữ liệu tháng khác. Không dựng được (ngoài phạm vi) → câu nhắc người dùng đổi tháng.
- **Hỏi khoảng nhiều tháng** (`QuestionMonthDetector.range` → `MonthRange`, 2–12 tháng, cắt tại tháng hiện tại):
  - Nhận: "trong 3 tháng", "3 tháng gần nhất / qua / gần đây", "last / past 3 months" (gồm tháng đang xem);
    "3 tháng trước", "previous 3 months" (3 tháng đủ trước tháng đang xem); "các / mấy tháng gần đây" (3), "nửa năm" (6),
    "nửa năm đầu / cuối"; "từ tháng 8 đến tháng 10", "tháng 8 - 10", "từ tháng 8 (đến nay)", "2026-09 đến 2026-11";
    "quý này / quý trước / quý 3", "Q3"; "từ đầu năm", "năm nay", "YTD". Không nhận: "3 tháng tới", "ngày 3 tháng 10",
    "tháng 3 năm nay". Khoảng tương đối tính theo **tháng đang xem**; "trong 3 tháng" gồm tháng đang xem (cần xác nhận với nghiệp vụ).
  - `MonthPlan.range` ≠ null: `mentioned` = các tháng trong khoảng; context phụ dựng từ tháng gần nhất trở về (tối đa 2).
  - `ChatOrchestrator` gọi `ScreenModule.answerGuideForRange` (default null) và chỉ nhận `directAnswer`; không có → LLM,
    câu hỏi kèm `rangeNote` (khoảng, tháng nào có dữ liệu, trả lời theo từng tháng). Không gán `answeredMonth`.
  - Cost Monitoring (`CostMonitoringAnswerGuide.range`): `CostMonitoringItemAnswers` (xuất nhiều lần nhất trên cả khoảng;
    1 vật tư / đơn giá khi khoảng ≤ 4 tháng) → `CostMonitoringRangeAnswers` (`range_top_item`, `range_top_detail`,
    `range_summary` – từng tháng Actual / Fluct, tháng đang chạy kèm dự báo, Nhận định: vượt lặp lại, % Fluct tăng / giảm dần;
    tháng không khung nào có Actual (chart chỉ có target, vd 2026-07) ghi "chưa có dữ liệu", không bỏ qua im lặng).
    `range_why` – "vì sao … tăng / giảm / vượt" (≤ 2 khung, không hỏi vật tư / máy…): bảng từng tháng + "Yếu tố (hệ thống
    tính)": Actual và Fluct đổi giữa tháng đã kết thúc đầu – cuối khoảng → chi tăng / target bị hạ / cả hai; vật tư tăng /
    giảm nhiều nhất giữa 2 tháng đó (`sumByItem`); tháng đang chạy chỉ nêu dự báo. Bất thường vật tư theo khoảng → `item_anomaly`
    của tháng đang xem (nếu nằm trong khoảng) hoặc tháng cuối khoảng, dòng đầu nói rõ "tính theo từng tháng".
    "Vì sao" khác (Ratio, > 2 khung, vật tư…) / ngày / khác → LLM. Template 1 tháng (manager, lookup, tổng quan) không dùng cho câu hỏi khoảng.
  - Câu chi tiết vật tư nhiều bộ phận (`item_most_issued`, `item_anomaly`, `item_price`): `CostTopItemsRepository.warmItemStats / warmItemMonthly /
    warmUnusualLines` đọc bảng 1 lần cho mỗi loại chi phí rồi tách theo bộ phận vào cache (trước: 1 truy vấn / khung). Lỗi → tự quay về truy vấn từng khung.
    Truy vấn tổng hợp ≥ 2 s ghi log `Assistant cost query slow kind=… cost=… ms=…`.
  - Hiệu năng câu hỏi theo khoảng: truy vấn các khung chạy song song trước khi dựng câu trả lời (warm); truy vấn top vật tư /
    cost center lấy kèm tổng khung (`SUM(SUM(Amt)) OVER ()` → nạp sẵn cache `findTotal`, bớt 1 truy vấn / khung); cache
    repository 6 giờ cho kỳ đã kết thúc hẳn (`toDate` trước đầu tháng hiện tại), 5 phút cho kỳ còn lại.
    `CostMonitoringAnswerGuide.range` giới hạn 45 s (luồng `assistant-range`): quá hạn → trả `range_slow` "đang tổng hợp, hỏi lại
    sau 1–2 phút" (gợi ý = chính câu hỏi), phần tính chạy nền tới hết để nạp cache. Test 0758: 3 tháng 30–42 s, 11 tháng
    262–277 s (FE hết chờ ~190 s, báo LLM_ERROR dù template đúng).
    Ngoại lệ: "N tháng gần đây / gần nhất / qua / trước", "các tháng gần đây" không hỏi vật tư / máy / cost center / Category
    → giữ template `multi_month` (`CostMonitoringManagerAnswers.multiMonthGuide`: các tháng **đã kết thúc**, không dự báo),
    xét sau item và trước `CostMonitoringRangeAnswers`. Vì vậy "Chi phí PRESS T&SL 3 tháng gần nhất?" = 08–10, còn
    "Trong 3 tháng PRESS T&SL thế nào?" = `range_summary` 09–11 (cần xác nhận với nghiệp vụ có thống nhất hai cách hiểu không).
  - Test case thủ công: bản đang dùng nằm ở repo web (`src/data/aiTestSuites/cost-monitoring/`, tab Bộ test); 2 file trong thư mục này là bản cũ (11/2026).
    [ai-test-cases-extra.json](ai-test-cases-extra.json) nhóm 42 (khoảng nhiều tháng) và 43 (sửa sau eval);
    [ai-test-cases-item-detail.json](ai-test-cases-item-detail.json) có bản sao các case vật tư (cùng id).

## 5. Cost Monitoring

`screenKey = cost-monitoring`. Params: `month` (`yyyy-MM` | `yyyy.MM`, trống = tháng hiện tại),
`simuWeek` / `plTgtMode` (`Simu_W1..Simu_W5`, trống = tuần mới nhất có số), `factory` + `category` (tùy chọn – ô đang
mở khi FE mở chat từ drawer: `PRESS|MOLD|GUIDE` (nhận cả `PR|MO|GU`) × `OT|T&SL|RM` (nhận cả `TSL`)). Lưới 3×3: bộ phận
PRESS / MOLD / GUIDE × loại chi phí OT / T&SL / RM; mỗi ô là một "khung".

Có `factory` + `category` hợp lệ (`CostMonitoringFocus`): context thêm dòng "Ô đang xem (mở từ drawer)…", và tool nào model
bỏ trống `div` / `cost` thì lấy theo ô này (`CostMonitoringToolArgs`). Thiếu / sai → chat chạy như cũ.

### Nguồn dữ liệu

| Nguồn | Dùng cho |
|---|---|
| `sp_CostMonitoringChart` | Dữ liệu chart theo ngày: FC, PL, Fluct (`fluctTgt`), Actual MTD, Estimate (`Est_MTD`) |
| `fn_CostActualDaily` | Actual theo ngày, gồm phân bổ chi phí chung (`sql/02_fn_cost_actual_daily.sql`); `sp_CostMonitoringChart` gọi hàm này. `CostTopItemsRepository` không gọi hàm mà lặp lại cùng bộ lọc trên `CostTool` / `CostRm`, chỉ lấy cost center trực tiếp |
| `F2_PL_TGT` | PL simulation theo tuần (`Simu_W1..W5`) |
| `F2_Working_Date` | Lịch làm việc (`WD_All`, `WD_Office`), Ratio theo ngày (`Adj_Ratio_PR/_MO/_GU`, `Adj_Ratio_KVH`) |
| `CostTool` | Chi tiết xuất vật tư T&SL (vật tư, cost center, máy) |
| `CostRm` | Chi tiết xuất vật tư RM |
| `CostOtDaily` | Actual OT theo ngày × PR / MO / PG / MG (K$), nạp từ file "FY.. Daily Cost monitoning.xlsx" qua `POST /api/cost-monitoring/ot/import` (`sql/07_cost_ot_daily.sql`). Không có vật tư / dòng xuất kho |

**Cache snapshot** (`CostMonitoringSnapshotLoader`): kết quả `sp_CostMonitoringChart` (snapshot) được cache trong bộ nhớ theo
(month, simuWeek, ngày hôm nay), dùng chung cho context / tool trợ lý, `GET /api/cost-monitoring/chart` và `/detail`
→ 3 nơi cùng số. TTL `cost-monitoring.snapshot-cache-ttl-seconds` (mặc định 180; ≤ 0 = tắt), nên số liệu mới trong DB
có thể trễ tối đa bằng TTL. `refresh=true` trên `/chart` hoặc `/detail` bỏ qua cache, load lại và ghi đè cache
(trợ lý dùng luôn số mới). Mỗi instance có cache riêng; lỗi không được cache.
Ratio theo ngày nằm trong snapshot (`CostMonitoringSnapshot.ratios`), đọc ngay sau SP. Không query `F2_Working_Date` riêng để lấy Ratio:
số sẽ lệch với FC+Inven trong cache. Đọc Ratio lỗi → snapshot vẫn dùng được, Ratio để trống tới khi hết TTL.

**Context thu gọn**: câu hỏi xác định được đúng 1 khung (`CostMonitoringQuestion.frame`: 1 bộ phận + 1 loại chi phí
trong câu hỏi, phần thiếu lấy từ ô drawer) → context chỉ có dòng của khung đó + Ratio bộ phận đó, thay 5 dòng tổng hợp
bằng 1 dòng ghi chú "khung khác: gọi explain_variance". Câu hỏi chung / nhiều khung → context đầy đủ. Câu hỏi có ý hỏi
khung khác ("khung khác", "khung nào", "các khung", "tất cả (các) khung / bộ phận / loại (chi phí)", en "other frames",
"all frames / divisions / cost types", "which" trừ "which day") cũng coi là câu hỏi chung (đủ context, không pre-fetch theo
khung; câu hỏi dự báo vẫn pre-fetch explain_variance). "tất cả" đi với từ khác (vd "tất cả vật tư của PRESS T&SL") vẫn là
câu hỏi 1 khung. Câu nối tiếp "còn … thì sao": chỉ xét phần "…" + ô drawer cho phần thiếu; ghép được đúng 1 khung
(vd drawer PRESS T&SL + "còn RM thì sao?" → PRESS RM) thì là câu hỏi 1 khung đó, không thì câu hỏi chung.
Ước lượng: ~2.6k → ~0.4k token (mẫu tháng đang diễn ra, 9 khung).

### Công thức

D = ngày dữ liệu hiện tại, N = số ngày trong tháng.

- **Fluct** (Fluctuating TGT, target chính) = FC × (1 + Ratio).
- **Ratio** = (Sale&Inven +/-) / Doanh số FC cả tháng của bộ phận;
  Sale&Inven +/- = (Doanh số thực tế MTD − Doanh số FC MTD) + (Tồn kho hiện tại − Tồn kho đầu tháng).
  Cùng một Ratio cho OT, T&SL, RM của một bộ phận. Ngày chưa tới dùng Ratio của hôm qua.
- **Estimate** (`Est_MTD`) = Actual cuối + phần COALESCE(PL, FC) các ngày còn lại, phân bổ theo `WD_All` (ngày nghỉ nhà máy không cộng);
  bắt đầu từ ngày có Actual cuối (= Actual ngày đó). Chưa có Actual (vd OT tháng chưa nạp) thì không có Estimate (hiển thị "-").
- **Actual OT**: Guide = PG + MG; số âm tính 0 (giống Excel `IF(K>0,K,0)`); Actual chỉ tới ngày cuối có dòng trong `CostOtDaily`
  (≤ hôm qua) – ngày chưa nạp không tính là 0, nên OT có thể dừng sớm hơn T&SL (trợ lý ghi "OT đến ngày X").
  PL trống mà có Estimate → ghi chú "(theo FC)".
- **Badge** = Actual / Fluct × 100 ("OK x%" / "Vượt x%"). **Tiến độ chuẩn** = ngày làm việc đã qua / ngày làm việc cả tháng × 100
  (`CostMonitoringSnapshot.elapsedShare`, `WD_Office`, cùng cách tính "FC+Inven MTD" của `/detail`; không đọc được lịch → theo ngày lịch).
  "Theo tiến độ nên chi" = Fluct mới nhất × tiến độ chuẩn; khung có Actual trễ hơn ngày D có thể lệch nhẹ với màn hình (màn hình lấy Fluct của
  chính ngày đó). Tốc độ chi, ngân sách / ngày, nhịp target / ngày cũng theo ngày làm việc (từ 2026-12-17).
- **% đã dùng hiển thị 1 chữ số** (`usedPct()`) tính từ Actual và Fluct đã làm tròn (43.6 / 77.0 = 56.6%); badge, tiến độ, quy tắc
  vượt vẫn theo số gốc (`pct()`).
- **Gần hết FC+Inven** (`nearlyUsedUp()`): chưa vượt, đã dùng ≥ 90% và đang chi nhanh hơn tiến độ. Ngưỡng 90% (người dùng xác nhận 2026-12-16) ở
  `CostMonitoringAssessment.NEARLY_USED_UP_PCT`.
- **Dự báo cuối tháng**: có Estimate → Estimate ngày cuối tháng (cơ sở "theo PL" hoặc "theo FC");
  không có Estimate → Actual + Fluct × phần ngày làm việc còn lại. Dự báo > Fluct ngày cuối tháng → "Dự báo vượt Fluct".
- **Rủi ro**: HIGH khi đã vượt hoặc dự báo vượt; WATCH khi chi nhanh hơn tiến độ (> 3 điểm %) nhưng dự báo trong Fluct; còn lại OK.
- **Kịch bản cuối tháng**:
  "Nếu từ nay chi đúng target" = Actual + Fluct × phần ngày làm việc còn lại;
  "Nếu giữ tốc độ hiện tại" = **projectedEom** (dự báo cuối tháng theo tốc độ chi hiện tại) = Actual / ngày làm việc đến Dk × ngày làm việc cả tháng,
  Dk = ngày có actual mới nhất của chính khung (RM thường trễ T&SL 1 ngày); **projectedOver** = projectedEom − Fluct
  (thêm projectedEom − FC). Câu hỏi "cứ chi như vậy / dự báo / cuối tháng" trả lời theo số này (rules.md);
  "Ngân sách còn lại mỗi ngày" = (Fluct − Actual) / ngày làm việc còn lại; "Nhịp target mỗi ngày" = Fluct / ngày làm việc cả tháng.
- Tháng đã kết thúc: không tính tiến độ / dự báo / kịch bản; thay bằng "Kết quả tháng" = Actual − Fluct.
- Mọi phần chênh hiển thị tính từ số đã làm tròn 1 chữ số (K$), để khớp phép trừ người dùng tự làm trên màn hình.

Chi tiết: comment đầu `CostMonitoringAssessment` và `knowledge.md`.

### Tool

Thứ tự gửi cho LLM giữ như bảng. Mọi tool có tham số tùy chọn `month`.

| Tool | Tham số | Trả về (tóm tắt) |
|---|---|---|
| `get_daily_series` | `div`, `cost`, `month_end` (tùy chọn) | Chuỗi theo ngày từ ngày 1 đến D (`month_end=true`, chỉ khi hỏi đúng 1 khung: đến cuối tháng, ngày sau D chỉ có Estimate / Fluct): ngày nghỉ, chi trong ngày, Actual cộng dồn, Estimate (MTD), Fluct trong ngày, Fluct theo tiến độ, % đã dùng, % thời gian. Dòng đối chiếu: Σ chi trong ngày = Actual cộng dồn mới nhất, kèm ngày âm; dòng "Estimate cuối tháng (theo PL / FC)" + "Ngày dự kiến vượt Fluct (theo Estimate)". Chi trong ngày tính trên số gốc, 2 chữ số (`CostMonitoringLookupAnswers.dailies`, cùng nguồn với `explain_variance`); dòng xếp sẵn "3 ngày chi lớn nhất" / "Ngày chi thấp nhất". |
| `get_top_items` | `div`, `cost` (T&SL, RM), `limit` | Top vật tư, top cost center, top máy (K$ 2 chữ số, % của Actual) + dòng "Tổng top N" mỗi danh sách (K$ cộng từ số đã làm tròn, % của Actual) + tổng; chỉ cost center trực tiếp, chưa gồm phân bổ. Chuỗi dữ liệu qua `CmText.clean` (gộp khoảng trắng: "PR   CT   CT2" → "PR CT CT2"). Mỗi vật tư kèm cost center dùng món đó nhiều nhất; "[Vật tư lớn nhất của cost center …]" = top 3 vật tư của cost center đứng đầu (`findItemCenters`; lỗi truy vấn → bỏ 2 phần này). |
| `compare_previous_month` | `div`, `cost` | Tháng trước: FC, Fluct, Act cuối tháng, Act cùng kỳ (ngày D), kèm số tháng này. "[Mức vượt FC+Inven]": mức vượt K$ / % và nguyên nhân của tháng trước (Actual) và tháng này (dự báo), kèm "Kết luận mức vượt" tính sẵn. |
| `explain_variance` | `div` (thêm `ALL`), `cost` | Giải thích chênh lệch, tính sẵn: chế độ IN_PROGRESS / OVER / CLOSED_WITHIN, tiến độ, dự báo, rủi ro, dự báo theo tốc độ chi hiện tại (projectedEom / projectedOver so với Fluct, FC, "Dự báo bằng % Fluct" = projectedEom / Fluct từ số làm tròn 1 chữ số), `ALL`: dòng xếp hạng bộ phận theo % đó, kịch bản, top ngày / vật tư, so cùng kỳ (RM, T&SL). |
| `get_ratio_trend` | `div` | Ratio theo ngày (bộ phận + KVH), Fluct theo ngày, tóm tắt đầu / cuối, ngày đổi chiều, ngày tăng / giảm mạnh nhất. |
| `get_item_insight` | `div`, `cost` (T&SL, RM), `mode`, `code` | Chi tiết vật tư từ dòng xuất kho, so với 3 tháng trước. `mode`: `most_issued`, `item` (cần `code`), `price_changes`, `anomalies` (khoản xuất lớn đã trừ hàng trả kho), `recurring` (top 10 theo K$ tháng này: lặp lại hằng tháng / không đều / mới phát sinh / mã biến thể, kèm K$ từng tháng trước). |

Pre-fetch: `RatioTrendPrefetchRule` chạy `get_ratio_trend` khi câu hỏi về xu hướng Fluct ("fluct" + vì sao / tăng / giảm…);
`div` rút từ câu hỏi, không nhắc bộ phận → chạy cả PRESS, MOLD, GUIDE.
**Phân loại intent** (`CostMonitoringIntentClassifier`): câu hỏi được chuẩn hóa (chữ thường, bỏ dấu tiếng Việt, `đ` → `d`,
gộp khoảng trắng: "bô phận" = "bộ phận" = "bo phan"), từ khóa viết không dấu, khớp nguyên từ. Bỏ qua câu hỏi khái niệm
("là gì / cách tính") và câu hỏi xu hướng Fluct.

| Intent | Khớp khi | Ghi chú |
|---|---|---|
| `why` | "vì sao", "tại sao", "nguyên nhân", "lý do", "do đâu", why, cause, reason | Cần xác định được đúng 1 khung; không thì xét intent kế tiếp |
| `compare` | ≥ 2 bộ phận, hoặc 1 bộ phận + ≥ 2 loại chi phí; hoặc "so sánh", "vs", "versus", "với", "chart nào", "bên nào", "tốt hơn", "tệ hơn", compare, better, worse | Bỏ qua khi nhắc tháng trước / cùng kỳ (`compare_previous_month` lo) |
| `ranking` | "nhất" (trừ "cập nhật"), "xếp hạng", rank, most, highest, worst | Bỏ qua khi hỏi vật tư / máy / cost center / Category hoặc theo ngày |
| `forecast_one` / `forecast_all` (+ `_current_rate`) | "cuối tháng", "dự báo", "cứ chi", "giữ tốc độ", "sẽ vượt", "(có) vượt … không / ko / chưa", forecast… | 1 bộ phận (câu hỏi / ô drawer) → `forecast_one`; còn lại `forecast_all` |
| `overview` | "bất thường", "cần theo dõi", "cần chú ý", "đáng lo", abnormal… | Không nêu đúng 1 bộ phận, không hỏi ô drawer, không nhắc tháng trước |

- Thứ tự ưu tiên: `why` > `compare` > `ranking` > `forecast` > `overview`. Không khớp intent nào → **không** mặc định
  overview: câu phân tích đúng 1 khung ("đánh giá", "phân tích", "rủi ro", "tình hình", "thế nào", "sao", "ổn không"…)
  hoặc câu hỏi từ drawer (trừ câu theo ngày) → `frame`; còn lại không pre-fetch, không khối KẾT LUẬN.
- **Template chỉ khi khớp CHẮC CHẮN** (`Result.certain`): có intent, không có từ "đánh giá", "so sánh", "tốt", "nên",
  "tại sao / vì sao", và chỉ khớp 1 intent trong `why` / `compare` / `ranking` / `forecast` (`overview` không tính là khớp
  thêm: "bất thường nhất" = xếp hạng). Khớp nhiều intent / có từ không chắc chắn → LLM (vẫn có khối KẾT LUẬN theo intent chính).
- Audit `intentMatch`: vd `primary=ranking; matched=ranking(nhat), overview(bat thuong); uncertain=-; template=yes`
  (thêm `ignored=…` khi tín hiệu bị bỏ, vd ranking vì hỏi vật tư).

`ExplainVariancePrefetchRule` chạy `explain_variance` theo intent:
- `forecast_*`: div / cost từ câu hỏi, thiếu thì theo ô drawer; vẫn thiếu div (hoặc ≥ 2 bộ phận) → `ALL` chế độ tóm tắt;
  thiếu cost → T&SL và RM (mỗi cost 1 lần gọi).
- `ranking`, `overview`: `div=ALL` chế độ tóm tắt (tham số ẩn `summary=true`, không khai báo trong schema gửi model: mỗi khung
  1 dòng FC / Fluct / Actual / cuối tháng / % Fluct / chênh Fluct, FC, nguyên nhân vượt + dòng xếp hạng gọn; ≤ 1500 ký tự mỗi loại chi phí,
  tổng ≈ 1.9k token), cost từ câu hỏi, thiếu → T&SL và RM.
- `compare`: khung = bộ phận (câu hỏi → ô drawer → cả 3) × loại chi phí (câu hỏi → ô drawer → T&SL, RM); ≤ 2 khung → mỗi
  khung 1 lần gọi bản đầy đủ; nhiều hơn → `div=ALL` tóm tắt.
- `why`, `frame`: 1 lần gọi cho khung đó (phần thiếu lấy từ ô drawer).

**"Dự báo vượt" – 2 cách** (`CostMonitoringAssessment`, dùng chung trợ lý / `/chart` / `/suggestions`):

| | Field | Cách tính | Dùng khi |
|---|---|---|---|
| CHÍNH | `estimateEom`, `estimateOver`, `estimateOverFc`, `estimatePctOfFluct`, `estimateOverPct`, `estimateBase` | PL Estimate (`estMonthEnd`); không có PL thì Act + Fluct / N × (N − D) (= `forecast`) | Mọi câu dự báo / bất thường / xếp hạng; banner, greeting, `/chart` `status` |
| PHỤ | `projectedEom`, `projectedOver`, `projectedOverFc`, `projectedPctOfFluct`, `projectedOverPct` | Tốc độ chi hiện tại: Act / ngày làm việc đã qua × ngày làm việc cả tháng | Chỉ câu "cứ chi như vậy / giữ tốc độ" (`Plan.atCurrentRate`), luôn ghi "theo tốc độ chi hiện tại" |

Trạng thái chính (`CostChartForecasts.status`): `OVER` (Act > Fluct) → `WILL_EXCEED` (estimate > Fluct) → `WITHIN` / `NO_DATA`.
`projectionsDisagree()`: 2 cách trái chiều so với Fluct → context / KẾT LUẬN thêm ghi chú "theo tốc độ chi hiện tại thì …".
Mọi phần chênh / % từ số làm tròn 1 chữ số; "Vượt Fluct %" = % Fluct (1 chữ số) − 100.

**Đếm khung dự báo vượt** (một quy tắc cho mọi câu trả lời, lời chào, context gửi LLM): `CostMonitoringAssessment.overOrWillExceed()` =
đã vượt thực tế HOẶC dự báo chính vượt. Khung đã vượt là **một phần** của số này, không cộng thêm; mẫu số = khung có dự báo.
Câu chữ dùng `CmText.forecastOverCount` / `CmText.alreadyPart`: "8/9 khung dự báo vượt FC+Inven, trong đó 1 khung đã vượt thực tế
(PRESS OT)". Nhóm liệt kê "…, chưa vượt thực tế (7 khung)" + "Đã vượt … (1 khung)" = 8. Câu "cứ chi như vậy" đếm tương tự theo tốc độ
chi hiện tại. Không tự đếm bằng `mainStatus()` ở chỗ mới.

**Cảnh báo thiếu số hôm qua** (`CostMonitoringDataGap`, tính từ snapshot, không truy vấn thêm): buổi sáng dòng xuất kho hôm qua có thể chưa
về đủ, SP coi phần thiếu là chi 0 nên Actual và Estimate thấp đi. Báo khi đang xem tháng hiện tại, hôm qua là ngày làm việc (`WD_Office`)
và tổng 3 bộ phận của T&SL hoặc RM trong ngày đó = 0.0 K$, hoặc dưới 30% trung bình các ngày làm việc trước có chi (cần ≥ 3 ngày). Ngưỡng 30%
chọn theo số ngày 22/12 (RM khoảng 20% trung bình), chưa đối chiếu nhiều tháng (cần xác nhận). OT, và RM chưa có dòng nào của hôm qua: không báo,
vì SP đã dừng ở ngày cuối có số. Nơi hiện: cuối câu trả lời template có Actual / dự báo (`CostMonitoringAnswerGuide.withDataGap`, "**Lưu ý:** …",
audit `intentMatch` có `dataGap=<ngày>`), dòng "Cảnh báo dữ liệu=" trong context gửi LLM, và câu "dữ liệu cập nhật đến đâu". Câu chỉ hỏi loại
chi phí không thiếu số thì không báo. Chỉ là cảnh báo: số trên biểu đồ và trong câu trả lời không đổi.

**Câu mở trùng từ khóa template** (`CostMonitoringAnswerGuide.openKind`, xét trước mọi template): giả định ngừng dùng vật tư rồi hỏi còn vượt
không; khung đã vượt thì xử lý thế nào; các khung có chung nguyên nhân không; "vì sao X không chi đồng nào"; "vượt là do A đúng không"
(trừ sản lượng / doanh số: có template); "có hợp lý không"; "số chưa đủ thì kết luận còn đáng tin không" → luôn qua LLM.

**Câu nối tiếp** (`CostMonitoringFollowUp`, xét trước `openKind`, chỉ khi `history` có câu người dùng): câu không nêu đủ khung và có từ chỉ lượt trước
("phần đó", "việc thứ hai", "như vậy", "tóm lại", "còn GUIDE thì sao", "vì sao vậy") → intent `open_follow_up`, qua LLM kèm khối "[Câu hỏi nối tiếp
lượt trước; khung đang nói tới: …]". Khung ghép từ các câu trước (cũ → mới), bắt đầu từ ô drawer. Câu tự đủ nghĩa vẫn dùng template.
Không áp dụng cho câu nhắc tháng khác hoặc khoảng nhiều tháng. Câu yêu cầu "1 câu" có thêm chỉ thị: đúng 1 câu, tối đa 2 con số.

**Nguyên nhân phần vượt** (`CmText.overCause`): phần vượt FC+Inven = target bị hạ (FC − FC+Inven) + phần vượt FC, theo Actual khi đã vượt / tháng đã
kết thúc, theo dự báo chính khi chưa vượt. Có ở dòng từng khung trong context, bản tóm tắt và "Kết luận chính" của `explain_variance`, khối
"[KẾT LUẬN – nguyên nhân …]". "Chi vượt tiến độ" đo theo FC+Inven đã bị hạ nên không coi là nguyên nhân; kèm thêm "Chi so với tiến độ FC".
Phần target bị hạ chỉ nói "theo Ratio", không suy ra sản lượng / doanh số / tồn kho. Mức tăng vật tư so với cùng kỳ không quy ra % của phần vượt (khác mốc so sánh).

`CostMonitoringAnswerGuide` (`AnswerGuide`, loại câu hỏi theo `ExplainVariancePrefetchRule.plan`; khối "[KẾT LUẬN …]" chỉ
ghi nhóm CÓ khung, mọi nhóm rỗng → 1 dòng khẳng định):
- Tổng quan / bất thường (`overview`), dự báo chung `div=ALL` (`forecast_all`): theo dự báo CHÍNH – dự báo vượt
  Fluct (chưa vượt thực tế), dự báo vượt FC nhưng trong Fluct, đã vượt thực tế, khung chỉ vượt theo tốc độ chi hiện tại
  (tham khảo). Mỗi khung 1 dòng `CmText.estimateBrief`, sắp theo % Fluct giảm dần (`BY_ESTIMATE_PCT_DESC`).
  Câu "cứ chi như vậy" (`forecast_all_current_rate`): nhóm theo tốc độ chi hiện tại (`CmText.projectedBrief`).
- So sánh (`compare`, luôn qua LLM): khối "[KẾT LUẬN – so sánh …]" cho đúng các khung được hỏi, mỗi khung 1 dòng: % đã
  dùng (Actual / Fluct), tiến độ (+ so với tiến độ K$), dự báo chính so với Fluct và FC (K$ và %), rủi ro; dòng
  "Khung tốt hơn theo dự báo chính = …" (% Fluct dự báo thấp hơn là tốt hơn; chênh < 1 điểm % → "tương đương"; tháng đã
  kết thúc theo Actual / Fluct). Chỉ thị: chỉ nói về các khung trên. Hỏi vật tư / máy… → chỉ thị riêng: gọi `get_top_items` từng
  khung rồi so danh sách top, không có dòng "Khung tốt hơn" ("So sánh vật tư X với Y" có template `item_compare`, không qua LLM).
- "… nhất" / "xếp hạng" (`ranking`): xếp hạng theo % Fluct dự báo chính + "Dự báo vượt Fluct nhiều nhất theo K$"
  + khung đã vượt (tháng đã kết thúc: Actual / Fluct). Câu hỏi nêu vật tư / máy / cost center / Category: vẫn cho gọi tool.
- Dự báo 1 khung (`forecast_one`, `forecast_one_current_rate`): 1 dòng mỗi khung được hỏi theo cách tương ứng; cấm gọi thêm tool;
  chỉ thị kèm cụm bắt buộc chép nguyên văn cho CẢ Fluct và FC (vd «MOLD T&SL: vượt Fluct +23.5 K$ (+30.1%); vượt FC +18.3 K$»).
- Tổng quan / dự báo chung: chỉ thị kèm câu mở đầu cố định do code đếm (vd "Có 4/9 khung dự báo vượt FC+Inven
  (theo nhịp FC+Inven):"); nhãn cơ sở theo `estimateBase` thực tế (PL / nhịp Fluct / trộn).
- "Vì sao / tại sao / nguyên nhân" về 1 khung (`why`, từ nhánh phân tích 1 khung / drawer): khối "[KẾT LUẬN – nguyên nhân …]"
  gồm chế độ, Chi vượt tiến độ (hoặc Phần vượt Fluct = Target bị hạ + Chi vượt FC), Fluct so với FC đúng chiều (Ratio dương
  = target được nâng, giảm khả năng vượt, không phải nguyên nhân); vẫn cho gọi tool.
- `why` + "tháng trước / cùng kỳ": khối "[KẾT LUẬN – so với cùng kỳ tháng trước …]" (`samePeriodConclusion`): chênh Actual cùng kỳ,
  FC, FC+Inven tính sẵn; chỉ thị nêu Category / vật tư cùng chiều với mức chênh trước, mục bù lại sau, dự báo tối đa 1 câu.
  Audit: `intentMatch` có `conclusion=same_period`.
- Cuối khối: dòng chỉ thị (dựa ĐÚNG KẾT LUẬN, "hôm nay" = tháng đến ngày có actual mới nhất, % ghi "(+25.3%)" / "bằng
  125.3% Fluct", câu tổng quan trả lời ngắn mỗi khung 1 dòng); có khung dự báo / đã vượt thì cấm "không có bất thường".
- "Vì sao X ngày N chi cao / thấp" (`asksWhyDay`: đúng 1 ngày, không hỏi vượt / dự báo / target, không phải "tính đến / từ ngày"):
  template `why_day`, trả lời cho đúng ngày đó; "ngày N/M" của tháng khác lấy số tháng M. Không xác định được ngày → LLM, không kèm kết luận cả tháng.
- So 2 ngày của 1 khung (`comparedDays`: đúng 2 ngày + từ so sánh; có hoặc không có "vì sao"): template `day_compare` – chênh tổng ngày, tách
  chi phí trực tiếp / phân bổ + điều chỉnh (số 1 chữ số, cộng đúng bằng mức chênh), 3 vật tư chênh nhiều nhất mỗi chiều.
  Khoảng ngày ("10-14/12"), 3 ngày trở lên, hỏi Category / máy / cost center → LLM.
- "Vì sao …" xác định được đúng 1 khung luôn là `why`, kể cả câu có từ dự báo ("Vì sao PRESS T&SL dự báo vượt?").
- `frame` / không khớp intent: không khối KẾT LUẬN, chỉ ghi `intentMatch` vào audit.

**Câu trả lời template** (`CostMonitoringAnswerTemplate`, `AnswerGuide.directAnswer`, không gọi LLM) cho `overview`,
`ranking`, `forecast_all`, `forecast_one` (+ `_current_rate`). Cùng danh sách khung / số / thứ tự với khối KẾT LUẬN
(`CostMonitoringAnswerGuide.frames`):
- Tổng quan / dự báo chung: câu mở đầu đếm số khung (`openingSentence`, vd "Có 8/9 khung dự báo vượt FC+Inven (theo PL),
  trong đó 1 khung đã vượt thực tế (PRESS OT):"), mỗi nhóm có khung: tiêu đề **đậm** ngắn, không viết hoa ("Dự báo vượt Fluct, chưa vượt thực tế", "Dự báo vượt FC
  nhưng trong Fluct", "Theo tốc độ hiện tại thì vượt (tham khảo)", "Đã vượt Fluct (thực tế)") + mỗi khung 1 dòng như
  KẾT LUẬN; nhóm rỗng bỏ; không có khung nào → 1 câu khẳng định ("Không khung nào dự báo cuối tháng vượt Fluct hay FC.").
  Khối KẾT LUẬN (gửi LLM) vẫn giữ tiêu đề cũ có chữ in hoa để nhấn mạnh.
- Xếp hạng: câu đầu = khung đứng đầu theo % Fluct (+ khung vượt nhiều nhất theo K$ nếu khác), danh sách đánh số, nhóm đã vượt.
- Dự báo 1 bộ phận: câu đầu = kết luận từng khung (vượt Fluct / vượt FC nhưng trong Fluct / trong cả 2), rồi mỗi khung 1 dòng
  nêu cả Fluct và FC (câu "cứ chi như vậy": kèm tốc độ K$/ngày).
- Tháng đã kết thúc: theo kết quả tháng (Actual so với Fluct / FC).
- Dòng cuối (nghiêng): "Số liệu tháng …, actual đến ngày …; <cơ sở>" – cơ sở theo `estimateBase` của các khung: mọi khung
  chưa có PL → "chưa có PL nên dự báo theo nhịp Fluct"; mọi khung có PL → "dự báo theo PL"; trộn → "dự báo theo PL; khung
  chưa có PL theo nhịp Fluct"; câu "cứ chi như vậy" → "dự báo theo tốc độ chi hiện tại".
- `suggestions` (tối đa 3, `kind = "dynamic"`): "Vì sao X vượt target?" / "Vì sao X dự báo vượt?" cho khung nổi bật,
  "Cứ chi như vậy thì X có vượt FC không?" (dự báo 1 bộ phận), "Vật tư nào chi nhiều nhất ở X?".
- Không dùng template (vẫn qua LLM, có khối KẾT LUẬN) khi (`templateEligible`): phân loại không chắc chắn (xem bảng intent),
  nêu vật tư / máy / cost center / Category, hỏi theo ngày, so với tháng trước / cùng kỳ, dự báo 1 bộ phận kèm hỏi khung
  khác (`asksOtherFrames`), hoặc không tìm thấy khung nào.

**Câu trả lời tra cứu** (`CostMonitoringLookupAnswers`, template, không gọi LLM): chạy TRƯỚC phân loại intent trong
`CostMonitoringAnswerGuide.guide`; không khớp / lỗi đọc dữ liệu → luồng intent như trên. Bỏ qua câu hỏi nguyên nhân,
so sánh, tháng trước / cùng kỳ. Khung: `CostMonitoringQuestion.frame` (câu hỏi + ô drawer); không ra đúng 1 khung → bộ
phận nêu trong câu (hoặc cả 3) × loại chi phí nêu trong câu (hoặc T&SL, RM); OT bỏ. Truy vấn DB từng khung chạy song song.

| Intent (audit `answerIntent`) | Khớp khi | Trả lời |
|---|---|---|
| `top_detail` | máy / cost center / Category ("loại vật tư", "nhóm vật tư") + "nhất / top / lớn / nhiều / tốn…"; không hỏi theo ngày. "máy" nhận theo câu có dấu (không nhầm "mấy") hoặc "máy nào / top máy / machine" | Mỗi khung xếp riêng (không cộng T&SL với RM): 1 khung → top 5; 2–3 khung → top 3 mỗi khung; nhiều hơn → top 1 mỗi khung. Máy chỉ T&SL (RM không ghi Machine; hỏi máy của RM → báo không có dữ liệu). Category = tổng thật theo Category (`sumByCategory`), không cộng từ top vật tư. Audit `intentMatch` có `dim=machine\|cost_center\|category` |
| `top_item` | vật tư + "nhất / top / lớn / chính / mắc / đắt…"; không hỏi máy / cost center / Category / theo ngày | 1 khung → top 5 vật tư; nhiều khung → vật tư lớn nhất mỗi khung + vật tư lớn nhất chung. "mắc / đắt / expensive": thêm số lượng + đơn giá TB = tổng chi / số lượng, ghi rõ xếp theo tổng chi |
| `top_day` | "ngày nào / hôm nào" + "nhiều / cao / lớn nhất"; không hỏi vật tư / máy… | Ngày chi lớn nhất (+ 2 ngày kế tiếp nếu 1 khung), % Actual đến nay |
| `remaining_budget` | "còn lại / tối đa / được chi / ngân sách" + "mỗi ngày / 1 ngày / per day" | (Fluct − Actual) / ngày làm việc còn lại của khung (`WD_Office`), so với tốc độ chi hiện tại → "cần giảm X%". Tháng đã kết thúc → không áp dụng |
| `anomaly_today` | "bất thường / đột biến / spike" + "hôm nay / hôm qua / mới nhất / gần nhất / today / latest" | Ngày có dữ liệu mới nhất; mỗi khung: ngày có chi gần nhất so với TB các ngày có chi khác (đột biến: ≥ 2 lần và ≥ 1.0 K$) + khoản ≥ 10% Actual trong ngày đó. Ghép thêm template tổng quan tháng dạng gọn (`compactOverview`: câu tóm tắt + nhóm đầu + footer) → intent `overview+anomaly_today` |

| `when_exceed_fc` | "khi nào / bao giờ" + "vượt" + FC (không nhắc Fluct / PL / BP) | Ngày đầu tiên Estimate (MTD) > FC tháng (FC cố định, khác mốc Fluct), kèm mốc Fluct để đối chiếu |
| `week_compare` | "tuần trước" + "so với / tốc độ / nhanh / chậm" | K$ / ngày làm việc (WD_All; không có lịch → ngày lịch) tuần này so với tuần trước, ghi rõ tuần này chưa đủ ngày |
| `trend` (nhiều khung) | xu hướng 2–3 khung | Ghép template xu hướng từng khung, 1 footer |
| `daily_target` | target / tgt / FC+Inven + "mỗi ngày / trên ngày / daily / per day" | FC+Inven (và FC) / số ngày làm việc (`WD_Office`), so với thực chi trung bình mỗi ngày làm việc |
| `forecast_bases` | nhắc cả PL và "tốc độ hiện tại / current pace" | Cuối tháng theo PL, theo tốc độ chi hiện tại và chênh lệch |

`remaining_budget` còn nhận "phải giảm chi bao nhiêu" và ghi cả K$/ngày cần giảm (`(tốc độ − ngân sách/ngày)` từ số làm
tròn 2 chữ số) và %. Template dự báo 1 bộ phận (`FORECAST_ONE`) thêm dòng "Thực tế: chưa vượt (Actual / Fluct); dự kiến
vượt Fluct từ dd/mm". `fold` đổi "nha may" → "nhamay" để "nhà máy" không bị hiểu là "máy".

**Câu hỏi cấp quản lý** (`CostMonitoringManagerAnswers`, template, không gọi LLM): chạy ĐẦU TIÊN trong
`CostMonitoringAnswerGuide.guide`; không khớp / thiếu dữ liệu / tháng đã kết thúc (loại cần dự báo) → luồng cũ. Câu tổng
hợp chỉ theo bộ phận / loại chi phí nêu trong câu (không bám drawer), mặc định 3 bộ phận × T&SL, RM; câu 1 khung dùng
`CostMonitoringLookupAnswers.frames` (có drawer). Câu nêu vật tư / máy / cost center / Category → bỏ qua.

| Intent | Khớp khi | Trả lời |
|---|---|---|
| `refuse_action` | duyệt / phê duyệt, "sửa / tăng / giảm target … lên / xuống N" | Từ chối: chỉ đọc số; target từ dữ liệu kế hoạch, Fluct = FC × (1 + Ratio) |
| `export_unsupported` | xuất Excel / PDF / file, export, gửi email | Chưa hỗ trợ; gợi ý "Báo cáo nhanh cho giám đốc" |
| `no_owner` | ai chịu trách nhiệm / phụ trách | Không có dữ liệu người; nêu bộ phận + cost center của khung |
| `no_production_data` | sản lượng / doanh số + do / vì / ảnh hưởng | Không có dữ liệu sản lượng; kiểm tra tiền đề (thực tế / dự báo) + chiều Fluct so với FC |
| `multi_month` | "N tháng gần đây / last N months" (2–6) | Kết quả từng tháng đã kết thúc (Actual so với Fluct / FC), gồm OT; tháng chưa nạp OT ghi "OT chưa có dữ liệu" |
| `factory_prev_month` | tháng trước / cùng kỳ + "toàn nhà máy / tổng / 3 bộ phận / tất cả" + so với / tăng / giảm | Tổng Actual cùng kỳ theo bộ phận và cộng chung, chênh K$ / %, bộ phận tăng nhiều nhất |
| `what_if` | "nếu / giả sử" + x% + giảm / tăng | Actual + (Estimate − Actual) × (1 ∓ x) so với Fluct, mức giảm tối thiểu để không vượt; ghi rõ là giả định |
| `no_forecast_history` | dự báo + hôm qua / thay đổi | Không lưu lịch sử dự báo; nêu dự báo hiện tại + chi ngày gần nhất |
| `forecast_reliability` | đáng tin / tin cậy / chính xác | Cách tính Estimate, % tháng đã qua, khung theo FC / PL, khung 2 cách dự báo trái chiều; không có % tin cậy |
| `badge_explain` | "badge", hoặc "vượt / OK x%" + ghi / hiện / vì sao | % dự báo = Estimate cuối tháng / Fluct; % thực tế = Actual / Fluct |
| `saving_total` | tiết kiệm / cắt giảm + tổng / bao nhiêu (không "mỗi ngày") | Tổng phần dự báo vượt Fluct (gộp) + tổng ròng ghi rõ |
| `total_forecast` | tổng chi phí / 3 bộ phận / toàn nhà máy + dự kiến / target | Cộng dự báo, Fluct, FC theo bộ phận và tổng (số đã làm tròn); OT không tính |
| `division_rank` | "bộ phận nào" + lo / tệ / nhất / rủi ro | Tiêu chí + tổng K$ dự báo vượt theo bộ phận + khung đơn lẻ nặng nhất |
| `report_list` | báo cáo + khung nào | Đã vượt thực tế trước, rồi dự báo vượt theo K$ giảm dần (kèm ngày dự kiến vượt); khung trong Fluct ghi riêng |
| `attention` | "cần (tôi) chú ý / lưu ý / quan tâm" | Tối đa 3 điểm: đã vượt → dự báo vượt nhiều nhất (+ ngân sách/ngày) → vượt sớm nhất → chi đột biến ngày gần nhất |
| `short_status` | ok hay không / tóm lại / ngắn gọn | 1–2 câu (1 khung: thực tế + dự báo + ngày dự kiến vượt) |
| `exec_summary` | tóm tắt / báo cáo nhanh / giám đốc / cấp trên / meeting / summary | Kết luận, 3 điểm chính, đề xuất theo dõi, ngày dữ liệu + cơ sở dự báo; "trong 3 câu" → đúng 3 câu |

Khoảng ngày truy vấn vật tư / máy / cost center giống `get_top_items`: đầu tháng → T&SL hôm qua, RM ngày cuối có dữ liệu (`CostMonitoringSnapshotLoader.actualCutoff`).
Lookup trả `toolsSufficient = false`: tắt `template-answers` thì LLM vẫn tự gọi tool.

`TopItemsPrefetchRule` (luồng LLM, khi tắt template hoặc lookup không trả lời được): câu hỏi vật tư / máy / cost center /
Category, không hỏi nguyên nhân / so sánh / theo ngày, xác định được khung (1 khung, hoặc 1 bộ phận không nêu loại chi phí →
T&SL + RM) → pre-fetch `get_top_items`, intent `top_items_prefetch`, `tool_choice: "none"` (1 lần gọi LLM thay vì 2).

`DailySeriesPrefetchRule` chạy `get_daily_series` cho câu hỏi theo ngày ("ngày nào", "hôm nào", "theo ngày", "từng ngày",
"đột biến", "ngày 25" / "25/10", "chi nhiều / ít nhất" không hỏi vật tư / cost center / máy, "khi nào / bao giờ / lúc nào (sẽ) vượt",
"when … exceed / over"). Đúng 1 khung (câu hỏi hoặc ô drawer) → `month_end=true`; ≥ 2 khung nêu rõ trong câu (tối đa 6)
→ mỗi khung 1 lần, `month_end=false` (đến D + dòng tóm tắt Estimate cuối tháng / ngày dự kiến vượt). Bỏ qua OT và câu hỏi khái niệm.

### Điều kiện gợi ý động (`CostMonitoringSuggestionConditions`)

| `when` | Điều kiện | Ưu tiên |
|---|---|---|
| `over` | Actual > Fluct | tier 0, weight = Actual − Fluct |
| `forecast_over` | Chưa vượt, dự báo cuối tháng > Fluct | tier 1, weight = phần dự báo vượt |
| `watch` | Rủi ro "Cần theo dõi" | tier 2, weight = Pct − Pace |
| `no_actual` | Khung chưa có Actual | tier 3 |
| `no_pl` | Tháng chưa có PL simulation (không có `{div}` / `{cost}`) | tier 3 |
| `fluct_below_fc` / `fluct_above_fc` | \|Fluct / FC − 1\| ≥ 3% (chỉ `{div}`) | tier 3, weight = \|Fluct / FC − 1\| |

Tối đa 2 câu động, mỗi khung tối đa 1 câu; phần còn lại là câu tĩnh. Greeting đếm số khung `over` / `forecast_over`.

## 6. API

Token và quyền: [docs/auth/README.md](../auth/README.md). `/api/cost-monitoring` cần quyền `COST_MONITORING` (`V` xem, `X` xuất / nạp OT),
`/api/assistant` chỉ cần đăng nhập. Khi `auth.enforce=false` (hiện tại), thiếu token / quyền vẫn cho qua và ghi log.
CORS cấu hình chung ở `CorsConfig` (`app.cors.allowed-origins`).

Tài liệu đầy đủ của `/api/cost-monitoring`: [docs/cost-monitoring/README.md](../cost-monitoring/README.md).

### `GET /api/cost-monitoring/chart`

Tham số: `month`, `simuWeek`, `refresh` (mặc định `false`; `true` = bỏ qua cache snapshot, load lại và ghi đè cache).
Đọc qua cache snapshot dùng chung (xem mục 5 – Cache snapshot).
Mỗi `charts[i]` có thêm `forecast` (`CostChartForecastDto`, do `CostChartForecasts.withForecasts` gắn, không lưu trong cache)
để FE dùng thay vì tự tính banner / badge:

| Field | Ý nghĩa |
|---|---|
| `status` | `OVER` (Actual > Fluct) / `WILL_EXCEED` (chưa vượt, dự báo chính > Fluct) / `WITHIN` / `NO_DATA`; tháng đã kết thúc: `OVER` / `WITHIN`. Số "N khung dự báo vượt" trong trợ lý và greeting `/suggestions` = `OVER` + `WILL_EXCEED`; banner FE nên đếm giống vậy (cần xác nhận ở repo FE) |
| `actualPctOfFluct` | Actual / Fluct × 100 (badge, chưa làm tròn) |
| `estimateBase`, `estimateEom`, `estimateOver`, `estimateOverFc`, `estimatePctOfFluct`, `estimateOverPct` | Dự báo CHÍNH (PL Estimate; không PL thì theo nhịp Fluct), K$ / % |
| `projectedEom`, `projectedOver`, `projectedOverFc`, `projectedPctOfFluct`, `projectedOverPct` | Dự báo PHỤ theo tốc độ chi hiện tại (hiển thị phải ghi rõ) |

Field cũ giữ nguyên (thêm field, không phá hợp đồng). Tháng đã kết thúc: các field dự báo = `null`.

### `GET /api/cost-monitoring/detail` (drawer 1 ô, không thuộc trợ lý nhưng dùng chung tính toán)

Tham số: `div` (PR|MO|Guide), `chart` (OT|T&SL|RM; URL-encode `T%26SL`) – cùng mã với `/chart`, response trả lại `div` / `chart` cùng mã, `month` (yyyy-MM, trống = tháng hiện tại),
`simuWeek`, `date` (yyyy-MM-dd trong tháng, chỉ lọc transactions), `page` (0-based), `size` (1..1000, mặc định 50),
`refresh` (như `/chart`).
Sai / thiếu → 400 `{status, message}`, vd "div must be one of PR, MO, Guide." / "chart must be one of OT, T&SL, RM."

- `kpi`: `fc`, `fluct`, `ratioPct`, `actMtd`, `estimateEom` (null → FE hiển thị "-"), `estimateNote` ("(theo FC)" khi PL trống
  mà có Estimate, tháng đang diễn ra; còn lại null), `pctOfFluct`, `currentRate`, `projectedEom`, `projectedOver`
  (so Fluct), `projectedOverFc`, `status` (OVER | OK | null khi chưa có Actual). Tháng đã kết thúc: `projectedEom` = Actual.
- `daily`: ngày 1 → `asOfDate` (ngày có actual mới nhất của ô): `date`, `daily`, `cumulative`, `ratioPct`, `fluct`,
  `diff` (= cumulative − fluct). `daily` = chênh cumulative trên số 1 chữ số → Σ daily = `kpi.actMtd`.
- `transactions`: `CostTool` (T&SL) / `CostRm` (RM), cùng bộ lọc `fn_CostActualDaily`: cost center trực tiếp, T&SL thêm dòng chi phí chung × tỷ lệ (`share`);
  kỳ = ngày 1 → `asOfDate` (hoặc đúng `date`); sort thành tiền giảm dần; `totalElements`, `totalPages`, `totalAmountK`,
  `allocationK` (= Actual − tổng bảng, bình thường chỉ lệch làm tròn). Mỗi dòng: `date`, `code`, `name`, `category`,
  `qty`, `qtyUnit`, `unitPrice`, `amount` ($), `amountK`, `costCenter`, `costCenterName`, `machine`, `returns` (cặp xuất / trả kho, `null` = không có), `share` (`null` = dòng trực tiếp).
- `nonWorkingDays`, `pace`: ngày nghỉ và target phân bổ theo ngày làm việc (lịch `WD_Office`).
- OT: KPI / `daily` như T&SL, RM khi tháng đã nạp Actual OT (chưa nạp → chỉ FC / Fluct / Ratio); `transactions` luôn rỗng.

### Nạp Actual OT (`/api/cost-monitoring/ot/*`)

- `POST /ot/import` (multipart `file` .xlsx/.xlsm, `month?` yyyy-MM, `dryRun?`) – đọc sheet PressCOGS / MoldCOGS / PG+DP-COGS /
  MG-COGS, cột ngày B và cột "Actual / OT" (dò theo tiêu đề), thay toàn bộ dòng của (tháng, SubDiv) có trong file, xóa cache snapshot.
- `POST /ot/import-from-share` – BE đọc `cost-monitoring.ot.share-path` (tài khoản chạy BE phải đọc được share);
  job tự động `cost-monitoring.ot.share-cron` (mặc định `-` = tắt, file không đổi thì bỏ qua). Xem
  [Import OT từ share khi chạy Docker](#import-ot-từ-share-khi-chạy-docker).
- `GET /ot/status?month=` – 4 dòng PR / MO / PG / MG: số ngày, ngày cuối, tổng K$, lúc nạp, nguồn.
- Ghi cần quyền `COST_MONITORING` / `X` (`@RequirePerm`, token `Authorization: Bearer`; bỏ `cost-monitoring.ot.import-roles`); 401 / 403 / 503 dạng `{status, message}`.
- Upload cần `spring.servlet.multipart.max-file-size` / `max-request-size` ≥ 20MB (mặc định Spring 1MB).

#### Import OT từ share khi chạy Docker

`share-path` là đường dẫn **trong máy chạy BE**. BE chạy trên Windows (không Docker) dùng được UNC
`//192.168.0.6/dtp/...`. Chạy trong Docker Desktop thì **không** dùng được UNC:

- Container là Linux: `Path.of("//192.168.0.6/...")` thành thư mục cục bộ không tồn tại → 503 "BE không đọc được file trên share"
  (log WARN `share read failed (<tên exception>)`).
- Container không có phiên SMB / quyền domain của người dùng Windows. Mount CIFS trong Docker (`docker volume create --opt type=cifs`)
  đã thử với `spclt\it.production`, kể cả `sec=ntlmssp`: `permission denied` (nghi share chỉ nhận Kerberos – cần xác nhận với IT).
- Bind-mount ổ mạng (`Z:\`, `\\server\share`) trong Docker Desktop không thấy file.

Cách đang dùng: Windows copy file về thư mục local, container bind-mount thư mục đó (không đưa mật khẩu vào Docker).

1. Script copy `D:\Viet\Backlog\cost-ot\copy.cmd` (robocopy chỉ chép khi file đổi, giữ thời gian sửa → job BE bỏ qua khi file không đổi):
   ```cmd
   robocopy "\\192.168.0.6\dtp\9_Daily Costmonitoring" "D:\Viet\Backlog\cost-ot" "FY26 Daily Cost monitoning_FY26.xlsx" /R:2 /W:5 /NP /NJH /NJS
   ```
2. Task Scheduler `CostOT-Copy` chạy `copy.cmd` **16:00 thứ Tư hằng tuần**, tài khoản `it.production`.
   Nên bật "Run whether user is logged on or not" (lưu mật khẩu để vào được share) và
   "Run task as soon as possible after a scheduled start is missed" (cần xác nhận đã bật trên máy host):
   ```cmd
   schtasks /Create /TN "CostOT-Copy" /SC WEEKLY /D WED /ST 16:00 /TR "D:\Viet\Backlog\cost-ot\copy.cmd" /F
   ```
3. `D:\Viet\Backlog\build image_API.bat` chạy container với mount + biến môi trường (Spring map `COST_MONITORING_OT_SHARE_PATH`
   → `cost-monitoring.ot.share-path`, không cần sửa `application.properties`):
   ```bat
   set "OT_DIR=D:\Viet\Backlog\cost-ot"
   set "OT_FILE=FY26 Daily Cost monitoning_FY26.xlsx"
   docker run -d ^
     --restart unless-stopped ^
     -p 127.0.0.1:9101:8080 ^
     -v "%OT_DIR%:/data/cost-ot:ro" ^
     -e "COST_MONITORING_OT_SHARE_PATH=/data/cost-ot/%OT_FILE%" ^
     -e "COST_MONITORING_OT_SHARE_CRON=0 10 16 * * WED" ^
     --name backlog_be_container ^
     backlog_be
   ```
   Job BE chạy 16:10 thứ Tư (sau task copy 10 phút). Đổi lịch copy thì đổi cron cho khớp.
4. Kiểm tra: `docker exec backlog_be_container ls -l /data/cost-ot` thấy file `.xlsx`; nạp ngay không chờ lịch:
   Task Scheduler → `CostOT-Copy` → Run, rồi `POST /ot/import-from-share`.
5. **Bấm 1 nút trên web (Cost OT agent)**: `tools/cost-ot-agent/agent.js` (Node, không cần package) chạy trên máy host,
   chỉ nghe `127.0.0.1:9110`, `POST /copy` chạy đúng `copy.cmd` (không nhận tham số), 1 lần copy tại 1 thời điểm.
   Container gọi qua `http://host.docker.internal:9110/copy` (env `COST_MONITORING_OT_REFRESH_URL` trong `build image_API.bat`).
   - Cài: chạy `tools/cost-ot-agent/install.cmd` bằng tài khoản có quyền vào share (`it.production`) → chép vào
     `D:\Viet\Backlog\cost-ot-agent`, tự chạy khi đăng nhập (task `CostOT-Agent` nếu chạy bằng admin, không thì thư mục Startup).
   - Web: dialog Nạp OT → "Lấy từ server" → BE gọi agent chép file mới nhất → xem trước → Xác nhận (bước xác nhận không chép lại,
     ghi đúng file đã xem trước). Agent không chạy / robocopy lỗi → vẫn nạp bản copy cũ, cảnh báo hiện trong khung xem trước.
   - Log: `D:\Viet\Backlog\cost-ot-agent\agent.log`; kiểm tra `curl http://127.0.0.1:9110/health`.

Lưu ý:
- Task copy chạy bù muộn hơn 16:10 (máy tắt lúc 16:00) → job BE đã qua, dữ liệu chờ tuần sau; gọi `POST /ot/import-from-share` bằng tay.
- Năm tài chính mới đổi tên file (FY27…) → sửa tên trong `copy.cmd` và `OT_FILE` trong `build image_API.bat`.

### `GET /api/cost-monitoring/detail/transactions` (nhẹ, không chạy snapshot / SP)

Tham số: `div`, `chart` (như `/detail`), `from`, `to` (yyyy-MM-dd, bắt buộc, `from <= to`, cùng 1 tháng), `page`, `size` (như `/detail`).
Trả đúng shape `transactions` của `/detail` (cùng lõi `loadTransactionPage`), `allocationK` luôn `null` (không có Actual). OT → trang rỗng.

Tìm / lọc / sắp xếp server-side (không bắt buộc; không truyền → hành vi cũ). `CostMonitoringDetailService.parseFilter` → `CostTransactionFilter`:

| Tham số | Ý nghĩa |
|---|---|
| `q` | Từ khóa, tách theo khoảng trắng (≤ 10 từ, ≤ 200 ký tự), **AND**; mỗi từ tìm trong Code, Text, Category, mã + tên cost center, Machine. Không phân biệt hoa thường / dấu (`COLLATE Latin1_General_CI_AI`, Đ/đ → D/d). `%` `_` `[` được escape. |
| `sort` | `date\|qty\|unitPrice\|amountK` + `,asc\|desc` (thiếu chiều → desc). NULL luôn cuối; tie-breaker cố định (thành tiền giảm dần, ngày, mã…) để phân trang ổn định. Sai → 400. |
| `date`, `category`, `costCenter`, `machine` | Lặp lại được (`category=A&category=B`, ≤ 500 giá trị / cột): OR trong 1 cột, AND giữa các cột. `""` = ô trống. `costCenter` so theo **tên** cost center (`costCenterName`, giá trị FE hiển thị). Đọc bằng `getParameterValues` (không tách theo dấu phẩy). |

Có tìm / lọc / sắp xếp → 1 truy vấn `CostTopItemsRepository.findFilteredPage` (trang + `COUNT/SUM OVER ()`), không cache.
Trang đầu không tìm / lọc / sắp xếp thì cache 5 phút (kỳ tháng trước: 6 giờ), `refresh=true` đọc lại DB.
`totalElements` / `totalAmountK` tính theo bộ lọc. Log bước `findFilteredPage`.

### `GET /api/cost-monitoring/detail/transactions/facets`

Giá trị cho dropdown lọc 1 cột (kiểu Excel). Tham số: như `/detail/transactions` (trừ `page` / `size` / `sort`) + `column`
(`date|code|name|category|costCenter|machine`, bắt buộc), `facetQ` (tìm trong danh sách giá trị), `limit` (1..3000, mặc định 500).
Áp dụng `q` + bộ lọc các cột **khác** (bỏ bộ lọc của chính cột đang hỏi). GROUP BY, không tải dòng giao dịch. Log bước `findFacet`.

```json
{ "column": "costCenter", "from": "2026-11-01", "to": "2026-11-18", "total": 23, "truncated": false,
  "values": [{ "value": "Press ALL", "label": "Press ALL", "count": 214 }, { "value": "", "label": "", "count": 12 }] }
```

`date`: value `yyyy-MM-dd`, tăng dần; cột khác A→Z; `""` (ô trống) luôn cuối. `total` = số giá trị khác nhau; `truncated` khi bị cắt bởi `limit`. OT → rỗng.

### `GET /api/cost-monitoring/detail/transactions/export`

Cùng tham số (không `page` / `size`; nhận cả `q`, `sort`, `date`, `code`, `name`, `category`, `costCenter`, `machine` như trên)
→ file `.xlsx` (`cost_transactions_{div}_{chart}_{yyyyMMdd}-{yyyyMMdd}.xlsx`, `T&SL` → `TSL`).
Phần đầu: Div, Chart, Period, Unit, Scope, Rows, Total (K$), Exported at; bảng cùng cột với drawer, theo bộ lọc / thứ tự đang xem
(mặc định thành tiền giảm dần).
Validate + đếm dòng trước khi stream (lỗi → 400 JSON); quá 50 000 dòng → 400, yêu cầu thu hẹp khoảng ngày. SXSSF, đọc DB từng dòng.

### `POST /api/assistant/chat`

```json
{
  "screenKey": "cost-monitoring",
  "params": { "month": "2026-11", "simuWeek": "Simu_W2", "factory": "PRESS", "category": "T&SL" },
  "question": "Vì sao PRESS RM vượt target?",
  "history": [ { "role": "user", "content": "..." }, { "role": "assistant", "content": "..." } ],
  "lang": "vi"
}
```

```json
{
  "answer": "...",
  "sources": [ { "tool": "explain_variance", "div": "PRESS", "cost": "RM", "month": "2026-11" } ],
  "answeredMonth": "2026-10",
  "suggestions": [ { "text": "Vì sao PRESS T&SL dự báo vượt?", "kind": "dynamic" } ],
  "answeredBy": { "engine": "claude", "model": "claude-opus-5-5", "fallback": false }
}
```

- Giới hạn: câu hỏi ≤ 2000 ký tự; `history` giữ 6 lượt cuối, mỗi lượt ≤ 4000 ký tự; ≤ 20 params, mỗi giá trị ≤ 100 ký tự;
  `screenKey` dạng `^[a-z0-9-]{1,50}$`; `lang` = `vi` | `en` | `ja`. Câu hỏi rõ ràng bằng tiếng Anh / Nhật được trả lời bằng ngôn ngữ đó dù `lang` khác (`PromptGuard.effectiveLang`).
- `engine` (request, tùy chọn): trống / `auto` = như người dùng (Claude nếu được phép, không thì LLM nội bộ); `local` = chỉ LLM nội bộ;
  giá trị khác → 400. Không có giá trị ép dùng Claude: vẫn theo điều kiện của `ClaudeProvider`. FE tab Admin → Trợ lý AI → Bộ test dùng để so 2 LLM.
- `answeredBy`: nguồn câu trả lời. `engine` = `template` (code trả lời, không gọi LLM) | `claude` | `local`; `model` (không có với template);
  `fallback` = true khi Claude lỗi giữa chừng và LLM nội bộ trả lời lại.
- `sources`: tool đã gọi thành công, không trùng (khác `month` = phần tử khác), theo thứ tự gọi (pre-fetch trước).
- `answeredMonth`: chỉ có khi câu trả lời dùng dữ liệu tháng khác tháng đang xem.
- `suggestions`: câu hỏi gợi ý tiếp theo (cùng shape `/suggestions`); hiện chỉ có ở câu trả lời template
  (`answerSource = "template"`), rỗng → bỏ khỏi JSON; câu trả lời template có `sources: []`.
  FE hiển thị field này: cần xác nhận phía FE.

### `POST /api/assistant/translate`

Nút "Dịch" dưới câu trả lời trong khung chat. Code: `core/chat/AnswerTranslator`.

```json
{ "screenKey": "cost-monitoring", "text": "**PRESS RM** dự kiến vượt…", "lang": "ja" }
```

```json
{ "text": "**PRESS RM** は超過する見込みです…", "lang": "ja" }
```

- `text` ≤ 8000 ký tự; `lang` = `vi` | `en` | `ja` (bắt buộc); sai → 400.
- Chọn LLM như `/chat`: Claude nếu `ClaudeProvider` cho phép, lỗi → LLM nội bộ. Tính vào cả 2 hạn mức rate limit.
- Bản dịch bị cắt do hết `max_tokens` → 503 `LLM_TRUNCATED` (không trả bản thiếu).
- Không ghi audit JSONL; gọi Claude vẫn ghi `claude.audit_log`, thống kê chi phí với intent `translate`.
- `/chat` vẫn từ chối câu hỏi nhờ dịch (`PromptGuard`).

### `GET /api/assistant/suggestions`

`?screenKey=cost-monitoring&month=2026-11&lang=vi&count=4&exclude=...&exclude=...`

```json
{
  "greeting": "...",
  "suggestions": [ { "text": "Vì sao PRESS RM vượt target?", "kind": "dynamic" }, { "text": "...", "kind": "static" } ]
}
```

Không gọi LLM, không rate limit. Tham số màn hình lấy đúng theo `ScreenModule.paramSpec()`. `screenKey` không có file gợi ý → `suggestions: []`.

### `GET /api/assistant/config`

```json
{ "name": "Anh Vê" }
```

Cấu hình hiển thị cho FE (tên mascot = `assistant.name`). Không gọi LLM, không rate limit.

### `POST /api/assistant/eval?screenKey=<key>[&group=<nhóm>]`

Chỉ có ở profile `dev` (profile khác → 404). `group`: không truyền = câu không ghi nhóm (hồi quy); `open` = câu hỏi mở; `all` = tất cả. Xem [mục 10](#10-kiểm-tra-chất-lượng).

### `GET /api/admin/assistant-logs` (admin xem audit log)

Code: `assistant/core/audit/admin/`. Đọc thẳng file audit JSONL ([mục 10 – Audit log](#audit-log)), không dùng DB.

- **Quyền**: `ASSISTANT_LOG` – list / `/{rid}` / `/stats` = `V`, `/export` = `X` (`@RequirePerm`, theo
  `vw_F2_ProductionControl_EmpPerm`, token `Authorization: Bearer`). `auth.enforce=true`: thiếu / sai token → 401,
  thiếu quyền → 403; `false`: chỉ log WARN "would-deny".
- **Bộ lọc chung** (list / stats / export): `from`, `to` (`yyyy-MM-dd`, theo ngày trong `timestamp`; thiếu `to` → hôm nay,
  thiếu `from` → `to` − 6 ngày; khoảng ≤ 92 ngày), `userId` (khớp đúng, không phân biệt hoa thường),
  `q` (chứa trong câu hỏi hoặc câu trả lời, không phân biệt hoa thường, ≤ 200 ký tự), `ok` (`true`/`false`),
  `source` (`chat`/`eval`), `minMs` (`totalMs` ≥ minMs).
- **Đọc file**: chỉ mở file của các ngày `from` .. `to`+1 (dòng cuối ngày có thể rơi sang file ngày sau), lọc lại theo
  `timestamp`. Dòng JSON lỗi / thiếu `timestamp` bị bỏ qua (log WARN số dòng). Lọc, sắp xếp trong bộ nhớ mỗi request.

| Endpoint | Tham số thêm | Trả về |
|---|---|---|
| `GET /api/admin/assistant-logs` | `sort` (`timestamp`\|`totalMs`), `order` (`asc`\|`desc`), mặc định `timestamp desc` (cũng nhận `sort=totalMs,asc`); `page` (từ 0, mặc định 0), `size` (1–200, mặc định 50) | `PageResponse` gồm `{ rid, timestamp, userId, screenKey, question (cắt 200 ký tự), ok, errorCode, totalMs, llmCallCount, promptTokens }`. `promptTokens` = tổng mọi lần gọi LLM |
| `GET /api/admin/assistant-logs/{rid}` | – | Dòng JSON đầy đủ như trong file. Quét file mới nhất trước, lấy bản mới nhất. `rid = "-"` (eval) → 400; không thấy → 404 |
| `GET /api/admin/assistant-logs/stats` | – | `{ from, to, totalQuestions, errorCount, errorRate (%, 1 số lẻ), avgMs, p50Ms, p95Ms, byDay: [{ date, count, errorCount, avgMs }], topUsers: [{ userId, count }] (10), slowest: [summary] (10) }`. `byDay` đủ mọi ngày trong khoảng; percentile kiểu nearest-rank; `topUsers` bỏ bản ghi không có `userId` |
| `GET /api/admin/assistant-logs/export` | `sort`, `order` như list | `.xlsx` (≤ 20 000 dòng, quá thì cắt và ghi "truncated" ở phần đầu): timestamp, rid, source, userId, screen, lang, ok, lỗi, các mốc ms, số lần gọi LLM, tokens, tools, model, reasoning, params, câu hỏi, câu trả lời |

Lỗi: `{ "status", "message" }` – 400 tham số sai, 401 / 403 quyền, 404 không thấy, 500 lỗi khác.

### Mã lỗi

Body: `{ "status", "code", "message" }`.

| HTTP | code | Khi nào |
|---|---|---|
| 400 | `BAD_REQUEST` | Validate / body sai, tham số màn hình sai |
| 429 | `RATE_LIMITED` | Vượt 10 request/phút/IP (`/chat`), kèm `Retry-After` |
| 503 | `LLM_BUSY` | Vượt `assistant.llm.max-concurrent` |
| 503 | `LLM_TRUNCATED` | Content rỗng, `finish_reason=length` |
| 503 | `LLM_EMPTY` | Content rỗng, lý do khác |
| 503 | `LLM_ERROR` | LLM lỗi HTTP / timeout / không kết nối / quá 170 giây |
| 500 | `INTERNAL` | Lỗi khác (vd SQL khi lấy context) |

## 7. Hậu xử lý câu trả lời

`AnswerPostProcessor`, chạy cho mọi màn hình (cả câu trả lời template):

0. **Chuẩn hóa ký tự** (`normalizeTypography`): gạch nối Unicode U+2010 / U+2011 (gpt-oss hay sinh trong mã vật tư,
   vd `MDC‑25MX`) → `-`; khoảng trắng không ngắt U+00A0 / U+202F / U+2007 → dấu cách; `6.8 %` → `6.8%`.
   Giữ nguyên gạch ngang `–` (khoảng ngày) và dấu trừ `−` (công thức).
   **Bỏ nhãn khối dữ liệu nội bộ** (`stripBlockLabels`): `[Dữ liệu tháng … (được hỏi trong câu hỏi)]`, `[Kết quả … đã tra sẵn]`
   (kèm "trong phần / mục" và dấu ngoặc kép quanh nhãn) nếu model trích ra (test 2026-11-12 ext-254).
1. **Thay mã nội bộ** còn sót theo `resources/assistant/screens/{screenKey}/codes.json`
   (`{ "MA": { "vi": "nhãn", "en": "label" } }`). Chỉ thay khi mã là từ đứng riêng; thứ tự trong file = thứ tự thay.
   Có thay thì log WARN kèm danh sách mã (dấu hiệu nên sửa `knowledge.md` / `rules.md`).
2. **Dấu thập phân** (`lang = vi`): cụm "số,số" có đúng 1 dấu phẩy → dấu chấm (`5,5` → `5.5`, `175,2` → `175.2`, `0,500` → `0.500`).
   Giữ nguyên: `1,234,567` (nhiều nhóm nghìn); `1,234` / `175,234` (1–3 chữ số + đúng 3 chữ số, không bắt đầu bằng 0 → coi là
   phân cách nghìn); `5, 6` (có khoảng trắng sau dấu phẩy).
3. **Ngoại lệ "ngày 5,6"**: ngay sau "ngày" / "ngay" / "day" / "days" (bỏ qua khoảng trắng) thì `5,6` là danh sách ngày, giữ nguyên dấu phẩy.
4. **Chữ đậm tiếng Nhật** (`separateJapaneseBold`, chỉ khi câu trả lời có kana): `**79.4 K$**で` → `**79.4 K$** で`. Tiếng Nhật viết liền nên
   Markdown không nhận `**` đứng cạnh dấu câu / ký hiệu, làm lộ `**` và đậm lệch đoạn.

## 8. Hướng dẫn thêm màn hình mới

Ví dụ `screenKey = machine-monitor`.

### Phía BE

1. **Java**: sao chép `assistant/screens/_template/` → `assistant/screens/machinemonitor/`, đổi package và tên lớp
   (`TemplateModule`, `TemplateContextProvider`, `ExampleTool`).
2. **Resources**: sao chép `resources/assistant/screens/_template/` → `resources/assistant/screens/machine-monitor/`
   (tên thư mục = `screenKey`).
3. Trong module: đổi `SCREEN_KEY`, khai báo `paramSpec()`, viết `buildContext` (gọi service sẵn có, không query DB riêng
   nếu đã có service). Nếu màn hình có tháng: `supportsMonthQuestions()`, `buildCompactContext`, `paramsForMonth`.
4. Viết tool (`AssistantTool`): kết quả `Nhãn=giá trị`, số có dấu khi là chênh lệch, nhãn theo `lang`, không lộ mã nội bộ;
   kết luận so sánh đặt trong lớp Assessment riêng. Thêm `PrefetchRule` nếu cần.
5. Thêm `@Component` cho module, tool, prefetch rule (lớp mẫu cố ý không có).
6. Viết `knowledge.md`, `rules.md`, `codes.json`, `suggestions.json` (+ `suggestionConditions` / `suggestionGreeting` nếu có câu động), `eval.json`.
7. Chạy eval (profile dev) khi được yêu cầu: `POST /api/assistant/eval?screenKey=machine-monitor`.
8. Không thêm từ khóa nghiệp vụ vào `core/`. Cập nhật tài liệu này ([mục 5](#5-cost-monitoring), [mục 12](#12-lịch-sử-thay-đổi)).

### Phía FE (repo FE, chi tiết cần xác nhận)

1. Khai báo route của màn hình → `screenKey` trong `mascotMessages.ts` (cùng giá trị với `SCREEN_KEY` của BE).
2. Trong màn hình, dùng `useMascotParams` để gửi tham số màn hình (đúng tên trong `paramSpec()`, vd `month`) cho `/chat` và `/suggestions`.
3. Tùy chọn: màn hình có khái niệm tháng thì dùng `useMascotMonthControl` để mascot đổi tháng đang xem
   (vd khi response có `answeredMonth` hoặc gợi ý đổi tháng). (cần xác nhận hành vi cụ thể)

### Checklist

- [ ] `SCREEN_KEY` BE = `screenKey` FE = tên thư mục resources.
- [ ] `paramSpec()` khớp tên tham số FE gửi; log không có WARN `unknown=` / `invalidFormat=`.
- [ ] Module, tool, prefetch rule có `@Component`; log khởi động `Assistant screens registered` có `screenKey` mới.
- [ ] Log khởi động `prompt texts loaded`, `suggestions loaded` có `screenKey` mới.
- [ ] Tool trả `Nhãn=giá trị`, không có mã nội bộ; mã có thể lọt ra đã có trong `codes.json`.
- [ ] `eval.json` có ít nhất các câu hỏi chính; chạy eval pass (khi được yêu cầu).
- [ ] Cập nhật mục 5 (nếu là màn hình có tool riêng, thêm mục con) và mục 12 của tài liệu này.

## 9. Sửa hành vi AI không cần sửa code

Phần lớn lỗi trả lời sửa được bằng văn bản trong `resources/assistant/screens/{screenKey}/`, rồi **restart** BE
(các file chỉ đọc và cache khi khởi động):

| Muốn | Sửa |
|---|---|
| Model hiểu sai khái niệm, công thức, nhãn | `knowledge.md` |
| Model vi phạm cách trả lời (độ dài, cách gọi tool, cách nói số) | `rules.md` (mỗi dòng `- ...`) |
| Mã nội bộ lọt ra câu trả lời | `codes.json` |
| Câu gợi ý tĩnh / mẫu câu động | `suggestions.json` |
| Thêm câu kiểm tra hồi quy | `eval.json` |

Kiến thức dùng chung mọi màn hình: `resources/assistant/core/common.md`. Tên mascot không viết cứng trong các file `.md`:
dùng `{{assistantName}}` (đổi tên bằng `assistant.name`). Quy tắc chung (CORE_RULES) nằm trong `PromptBuilder` – sửa là sửa code.

**Mẹo viết `knowledge.md` cho model nhỏ (20B):**

- Thêm **ví dụ hỏi–đáp** ngắn cho các câu hay hỏi; model bắt chước ví dụ tốt hơn làm theo mô tả.
- **Tránh tên bảng / SP / cột DB**; dùng đúng nhãn mà context / tool gửi (vd "Badge=…", "Chi vượt tiến độ=…").
- Giải thích công thức kèm **số minh họa** (vd "FC = 100, Ratio = −5% → Fluct = 95").
- Viết khẳng định ngắn, mỗi ý một dòng; nói rõ điều chưa có dữ liệu để model không suy đoán.
- Không lặp quy tắc chung đã có trong lõi; quy tắc trùng hoặc mâu thuẫn làm model khó làm theo.

## 10. Kiểm tra chất lượng

### Eval

- `resources/assistant/screens/{screenKey}/eval.json`: `[{ question, month, params?, mustContain, mustNotContain, llmCallCount?, answerSource?, answerIntent?, group?, checklist? }]`.
  `month`: `"current"` = tháng lúc chạy eval (câu về "tháng này", dự báo, hôm nay, ngân sách còn lại…); `yyyy-MM` = tháng cố định
  (câu có ngày / số cụ thể, hoặc câu kiểm tra tháng đã kết thúc).
  Biến trong `question` / `mustContain` / `mustNotContain`, tính theo tháng của case (vd 2026-12): `{{month}}` = 2026-12,
  `{{prevMonth}}` = 2026-11, `{{mm}}` = 12, `{{lastDay}}` = 31. Tháng sai dạng hoặc biến không có → case đó báo lỗi (`EvalMonthResolver`).
  Case `current` không viết số K$ hay ngày cụ thể. Nên chạy khoảng từ ngày 8 đến trước ngày làm việc cuối tháng: đầu tháng chưa đủ Actual
  (chưa có Chủ nhật nào), ngày cuối tháng không còn "ngày chưa tới" / ngân sách còn lại. Câu "hôm qua" có thể trượt nếu hôm qua là ngày nghỉ.
  `answerSource` (`llm` / `template`), `answerIntent` (vd `ranking`, `compare`): tùy chọn, khác thực tế → fail.
  `params` (tùy chọn): tham số màn hình gửi kèm như FE, vd ô drawer `{ "factory": "PRESS", "category": "T&SL" }`.
  `llmCallCount` (tùy chọn): số lần gọi LLM kỳ vọng, vd `0` = câu trả lời template; khác → fail
  (kết quả có `llmCallCount`, `answerSource`, `answerIntent`, `mismatches`). Chạy eval khi `template-answers.enabled = false`
  thì các case `llmCallCount: 0` sẽ fail (đúng kỳ vọng).
- `POST /api/assistant/eval?screenKey=<key>` (chỉ profile `dev`) gọi LLM thật, trả bảng pass/fail kèm câu trả lời.
  Kết quả phụ thuộc LLM nên có thể dao động giữa các lần chạy.
- **Câu hỏi mở** (`"group": "open"`): câu cần phân tích, không có template, để đo chất lượng trả lời của Claude. Không chạy trong lượt
  mặc định (tốn lượt gọi, tính vào ngân sách Claude trong ngày); chạy riêng bằng `&group=open`. `pass` chỉ kiểm phần chắc chắn: có qua LLM,
  đúng khung, không lộ mã nội bộ. Chất lượng do người đọc chấm theo `checklist` (chép sang kết quả, không tính vào `pass`).
  Kết quả có thêm `model`, `effort` (biết câu do Claude hay LM Studio trả lời) và `toolCalls` (tool model tự gọi; `tools` gồm cả pre-fetch).
  Khi thêm câu: đặt `"answerSource": "llm"`; câu bị template trả lời thay sẽ trượt với `answerSource: expected=llm actual=template`.

### Log cần xem

Log chung không ghi câu hỏi, câu trả lời, params, tham số tool (những thứ này chỉ có trong [audit log](#audit-log)).
Kết quả tool chỉ log DEBUG ở profile `dev`.

Điều tra chậm: `RequestTimingFilter` (package `logging`) gắn `requestId` 8 ký tự hex vào MDC cho
`/api/assistant/chat` và `/api/cost-monitoring/detail`; mọi dòng dưới đây có `rid=…` để lọc theo 1 request
(`grep "rid=ab12cd34"`). Ngoài 2 path này `rid=-`.

| Log | Xem gì |
|---|---|
| `Request timing: rid=… method=… path=… status=… durationMs=…` | Tổng thời gian HTTP (gồm serialize response) |
| `Assistant step: rid=… step=context\|askedMonths\|prefetch durationMs=…` | Dựng context màn hình / context tháng được hỏi / tổng pre-fetch |
| `LLM call: rid=… finish_reason=… promptTokens=… completionTokens=… toolCalls=… durationMs=…` | Từng lần gọi LLM (thứ tự dòng = thứ tự lần gọi): `length` = hết token; `promptTokens` gần Context Length = context bị cắt |
| `Assistant tool: rid=… name=… round=… outcome=… durationMs=…` | Tool nào được gọi, ở vòng nào (`round=0` = pre-fetch), thành công hay lỗi |
| `Assistant chat: rid=… screenKey=… ok=… llmCalls=… extraMonths=… promptTokens=… durationMs=…` | Tổng kết một câu hỏi |
| `cost-monitoring detail: rid=… step=snapshot\|countRows\|findTotal\|findLines\|total durationMs=…` | `/detail`: snapshot (SP `sp_CostMonitoringChart` + Ratio), các truy vấn transactions, tổng service. `countRows` / `findTotal` / `findLines` cũng log ở `/detail/transactions` (`rid=-`) |
| `Claude failed, fallback to local LLM` | Claude không trả lời được, câu hỏi đã chạy lại bằng LM Studio; dòng WARN / ERROR ngay trước cho biết lý do |
| `Claude audit: START failed` / `END failed` | Không ghi được `claude.audit_log` (`code` = mã lỗi SQL: 50003 LogId sai / đã END, 50004 workspace sai) |
| `Claude: daily budget reached` | Hết ngân sách ngày, dùng LM Studio đến hết ngày |
| `tool round limit reached` / `total time limit reached` | Chạm giới hạn 3 vòng tool / 170 giây |
| `replaced internal codes in answer` | Mã nội bộ lọt ra, cần sửa `knowledge.md` / `rules.md` |

### Audit log

File riêng để tra lại từng câu hỏi (logger `assistant.audit`, cấu hình trong `src/main/resources/logback-spring.xml`):

- Vị trí: `<assistant.audit.dir>/assistant-audit-yyyy-MM-dd.jsonl` (mặc định `logs/assistant/…`), UTF-8,
  sang ngày mới thì sang file mới, giữ 90 ngày. `logs/` đã có trong `.gitignore`.
- Ghi bất đồng bộ (`AsyncAppender`, hàng đợi 1024, không chặn request; hàng đợi đầy thì bỏ dòng). Không ghi vào log chung.
- Bật/tắt: `assistant.audit.enabled` (mặc định `true`). File chỉ được tạo khi có dòng đầu tiên.
- Mỗi request `/api/assistant/chat` đi vào `ChatOrchestrator` ghi **đúng 1 dòng** khi kết thúc, cả thành công lẫn lỗi
  (`AssistantAuditLogger`). Request bị chặn trước đó (rate limit 429, body JSON sai) không có dòng audit.
  Eval (`/api/assistant/eval`) cũng ghi, với `source = "eval"`, `userId = null`.
- Tra cứu: API admin `GET /api/admin/assistant-logs` (list / chi tiết / thống kê / export, quyền `ASSISTANT_LOG` – xem [mục 6](#6-api)),
  hoặc trên server: `grep '"rid":"ab12cd34"' logs/assistant/assistant-audit-2026-11-09.jsonl`, `jq` theo field.

| Field | Nội dung |
|---|---|
| `timestamp` | Thời điểm kết thúc, ISO-8601 có múi giờ (ms) |
| `rid` | requestId, trùng `rid=` trong log chung (`RequestTimingFilter`); eval: `-` (filter không đo `/eval`) |
| `source` | `"chat"` (`POST /api/assistant/chat`) hoặc `"eval"` (`POST /api/assistant/eval`, mỗi case 1 dòng) |
| `screenKey`, `lang` | Màn hình, ngôn ngữ (lỗi validate: giá trị thô FE gửi) |
| `userId` | Mã nhân viên của phiên đăng nhập (token). Khi `auth.enforce=false` và không có token: tạm lấy header `X-Employee-Id` (`[A-Za-z0-9_-]{1,32}`, chữ hoa; sai dạng / thiếu → `null`, chưa xác thực). Không ghi tên |
| `params` | Tham số màn hình đã validate (vd `month`, `simuWeek`, ô drawer `factory` / `category` hoặc `div` / `cost`); lỗi validate → `null` |
| `question` | Câu hỏi (đã trim; lỗi validate: bản thô, cắt 2000 ký tự) |
| `answer` | Câu trả lời đầy đủ sau hậu xử lý; lỗi → `null` |
| `ok`, `errorCode`, `errorMessage` | Kết quả; `errorCode` cùng mã API trả FE (`BAD_REQUEST`, `LLM_BUSY`, `LLM_ERROR`, `LLM_TRUNCATED`, `LLM_EMPTY`, `INTERNAL`); `errorMessage` = message exception (≤ 1000 ký tự) |
| `totalMs` | Tổng thời gian trong `ChatOrchestrator` |
| `contextMs`, `askedMonthsMs`, `prefetchMs` | Dựng context, context tháng được hỏi (null nếu không có), tổng pre-fetch |
| `prefetchTools` | `[{ name, ms, outcome, output }]` – tool pre-fetch; `output` = kết quả gửi model (hoặc `error=…`), cắt 2000 ký tự |
| `llmCallCount`, `llmCalls` | Số lần gọi LLM; `[{ model, ms, promptTokens, completionTokens, finishReason }]` (lần gọi lỗi: `finishReason = "error"`). Claude: `promptTokens` gồm cả token cache |
| `toolCalls` | `[{ name, round, ms, outcome }]` – tool model gọi (`round` ≥ 1); `outcome`: `ok`, `invalid_argument`, `unknown`, `error <Exception>` |
| `model`, `reasoningEffort` | LLM cho ra câu trả lời. Claude: `assistant.claude.model` / `effort`. LM Studio: `assistant.llm.model`; `assistant.llm.reasoning-effort` nếu có, không thì mức `Reasoning:` của prompt (luôn `low`) |
| `answerIntent`, `forcedConclusion`, `toolChoice` | `AnswerGuide` của màn hình: loại câu hỏi (vd `overview`, `ranking`, `forecast_all`, `forecast_one`, `…_current_rate`, `why`; `null` = không có), có chèn khối kết luận không, `tool_choice` gửi LLM (`auto` / `none` / `none+retry_without_tools`; câu trả lời template: `null`) |
| `answerSource` | `"llm"` / `"template"` (câu trả lời do code render, `llmCallCount = 0`, không có `conclusion` / `promptChars`); `null` = lỗi trước khi chọn |
| `intentMatch` | Chuỗi debug cách màn hình phân loại câu hỏi (`AnswerGuide.intentMatch`): intent chính, từ khóa đã khớp theo từng intent, từ khóa không chắc chắn, tín hiệu bị bỏ, có dùng template không. `null` = màn hình không phân loại (vd câu khái niệm) |
| `conclusion` | Toàn văn khối kết luận đã chèn vào prompt (`null` = không có) |
| `promptChars`, `estimatedPromptTokens` | Tổng ký tự content các message của lần gọi đầu (chưa gồm mô tả tool) và token ước tính (`chars-per-token`); so với `llmCalls[0].promptTokens` để hiệu chỉnh |

Lưu ý: file chứa câu hỏi / câu trả lời (có thể có số liệu chi phí nội bộ) và mã nhân viên – chỉ người có quyền vào
server hoặc ADMIN (qua API admin) đọc; không gửi ra ngoài.

### Lỗi thường gặp

| Hiện tượng | Nguyên nhân | Cách xử lý |
|---|---|---|
| Claude luôn lỗi `AnthropicIoException` | Server không ra được `api.anthropic.com`, hoặc JVM không tin chứng chỉ của proxy công ty | Mở mạng / import CA công ty, xem [mục 2 – Claude API](#claude-api) |
| Gọi LLM treo đến timeout | JDK HttpClient thử nâng cấp HTTP/2 (h2c), LM Studio xử lý sai | Client đã ép HTTP/1.1; nếu đổi client phải giữ HTTP/1.1 |
| 503 `LLM_TRUNCATED` / content rỗng | Model dùng hết `max-tokens` cho reasoning | Giữ `Reasoning: low` cho câu đơn giản; tăng `assistant.llm.max-tokens`; rút gọn context |
| Trả lời tiếng Anh khi `lang = vi` | Model nhỏ bị kéo theo ngôn ngữ của context / tool | Đã có câu chỉ định ngôn ngữ ở đầu, cuối system prompt và cuối câu hỏi; thêm ví dụ tiếng Việt trong `knowledge.md` |
| Bịa số khi chưa gọi tool | Model trả lời từ trí nhớ thay vì gọi tool | (đề xuất) Thêm quy tắc "chưa có số thì gọi tool" trong `rules.md`; thêm `PrefetchRule` cho loại câu hỏi đó; kiểm tra `sources` |
| Thiếu ý / bỏ dữ liệu cuối context | Prompt vượt Context Length 16384 (xem `promptTokens`) | (đề xuất) Rút gọn `knowledge.md`, giảm `history`, giới hạn `maxResultLength` của tool; đặt phần quan trọng trước trong kết quả tool |

## 11. Giới hạn hiện tại

- **OT**: Actual chỉ có khi đã nạp file Daily Cost monitoring (theo đợt, có thể trễ hơn T&SL); không có chi tiết vật tư /
  máy / cost center, nên câu hỏi vật tư, "vì sao" theo khoảng nhiều tháng, so cùng kỳ theo vật tư chỉ tính T&SL, RM.
- **Chưa có doanh số / tồn kho chi tiết**: chỉ có Ratio; không giải thích được Ratio đổi do doanh số hay tồn kho.
- **Chưa bắt buộc đăng nhập**: `auth.enforce=false` nên `/api/assistant/*` vẫn gọi được khi không có token; rate limit theo IP (trong bộ nhớ, mỗi instance tính riêng).
- **Claude API**: đã build và chạy thử trên máy dev (2026-12-16, hỏi tay vài câu); chưa deploy server. Các
  thay đổi 2026-12-22 (cache 1 giờ, giới hạn kết quả tool, suất riêng) đã chạy eval: 28 lần gọi Claude đều thành công, chi phí ước tính 1.47 USD; chưa
  kiểm chứng cache sống quá 5 phút. 36/116 câu trượt trong lượt này vì `eval.json` viết cứng tháng 2026-11; đã đổi sang `month: "current"`, chạy lại 2026-12-22 17:08: 122/122 (116 template, 6 câu qua Claude).
- **Model 20B yếu suy luận nhiều bước**: vì vậy kết luận được tính sẵn bằng code; câu hỏi cần kết hợp nhiều tool / nhiều tháng dễ sai hơn.
- `get_top_items` / câu trả lời tra cứu chỉ tính cost center trực tiếp, chưa gồm chi phí chung phân bổ.
- `compare` vẫn qua LLM dù khối KẾT LUẬN đã tính sẵn đủ: audit 2026-11-10 model không chép "Khung tốt hơn = tương đương"
  và tự tính sai tỷ lệ ("≈ 129% so với MOLD" thay vì gấp ~2.3 lần). Đề xuất: template cho `compare` (chưa làm).
- Tiếng Nhật: context, tool, kết luận, chart và câu gợi ý dùng bản tiếng Anh; chỉ câu trả lời là tiếng Nhật, nên câu nào cũng qua LLM
  (kể cả câu có template) và tốn token. `JapaneseQuestionNormalizer` tạo bản từ khóa để nhận diện tháng / loại câu hỏi (ngày kiểu Nhật
  `12/1` = 1 tháng 12); LLM và audit nhận câu gốc. Từ nghiệp vụ mới: thêm vào `glossary-ja.json` của màn hình. LLM lỗi mà có template →
  trả bản tiếng Anh kèm 1 dòng báo. Chưa chạy thử với dữ liệu thật (2026-12-17).
- Câu tiếng Anh rất ngắn, không có từ nào trong `PromptGuard.ENGLISH_WORDS` / `ENGLISH_STRONG` ("PRESS T&SL top 3") → theo `lang` FE gửi.
- Số ngày làm việc còn lại theo `WD_Office` (tốc độ, ngân sách / ngày) khác lịch nhà máy `WD_All` (Estimate, `remaining_days`, `week_compare`).
- **"Dự báo vượt" đã thống nhất ở BE** (2026-11-09): định nghĩa chính = PL Estimate (không PL thì Act + Fluct / N × (N − D));
  trợ lý, `/chart` (`forecast.status`) và greeting `/suggestions` cùng dùng `CostChartForecasts.status`. Tốc độ chi hiện tại
  chỉ là dự báo phụ cho câu "cứ chi như vậy". Còn lại:
  - FE cần chuyển banner / badge sang `charts[i].forecast` (hiện FE tự tính – cách tính cần xác nhận ở repo FE).
  - `/detail` (drawer) KPI vẫn chỉ có `projectedEom / projectedOver / projectedOverFc` (tốc độ chi hiện tại) + `status`
    OVER/OK; chưa có nhóm `estimate*` – nên bổ sung để drawer khớp banner (chưa làm).
  - Tháng chưa có PL: dự báo chính = theo nhịp Fluct (Act + Fluct / N × (N − D)), luôn ≤ Fluct khi Act ≤ Fluct × D / N.
- Dò tháng: "T2".."T7" không kèm năm bị bỏ qua (trùng thứ trong tuần); "may" chỉ nhận khi kèm năm.
- Dữ liệu dòng xuất kho (CostTool / CostRm) có cả tháng trước 2026-08, còn chart chỉ có Actual từ 2026-08 (tháng 05–07 chỉ có
  target hoặc không có chart). Câu hỏi vật tư theo khoảng vẫn tính được các tháng đó; câu hỏi theo chart ghi "chưa có dữ liệu".
- Truy vấn dòng xuất kho lọc ngày qua `TRY_CONVERT(... UsedDate ...)` (không dùng được index) – khoảng dài vẫn chậm lần đầu;
  cần xác nhận kiểu cột `UsedDate` trước khi thêm điều kiện lọc trực tiếp trên cột (hoặc bảng tổng hợp theo tháng).
- Ngày actual mới nhất bằng 0 ở mọi khung T&SL (vd 11/11 lúc dữ liệu chưa nạp xong) vẫn được coi là "có số" → "chi ngày gần
  nhất 11/11: 0.0 K$" (ext-111, 150). Chưa sửa – cần nghiệp vụ xác nhận ngày làm việc chi 0 là "chưa ghi nhận" hay "không phát sinh".
- Câu ghép "máy nào tốn nhất? có bất thường không?" chỉ trả phần top máy (ext-105); chưa ghép với item_change / spike theo máy.
- **TODO `div` / `cost` → `tags`**: `AssistantSource` (`sources` trong response), `SuggestionCondition` và placeholder
  `{div}` / `{cost}` trong `suggestions.json` vẫn mang khái niệm của Cost Monitoring. Đổi thành `tags` chung khi có màn hình thứ hai
  (ảnh hưởng hợp đồng API với FE).

## 12. Lịch sử thay đổi

| Ngày | Thay đổi |
|---|---|
| 2026-11-07 | Tạo tài liệu: kiến trúc sau tái cấu trúc core / screens, hướng dẫn thêm màn hình mới. Cost Monitoring có 5 tool: `get_daily_series`, `get_top_items`, `compare_previous_month`, `explain_variance`, `get_ratio_trend`. |
| 2026-11-07 | Sắp xếp lại theo 12 mục: thêm hạ tầng LLM, cách AI "biết" dữ liệu, nguồn dữ liệu và công thức Cost Monitoring, hậu xử lý, phía FE khi thêm màn hình, sửa hành vi không cần code, log và lỗi thường gặp. |
| 2026-11-07 | Cost Monitoring: dự báo cuối tháng theo tốc độ chi hiện tại (projectedEom / projectedOver; tốc độ theo ngày có actual của chính khung) trong explain_variance + rules; params `factory` / `category` (ô mở từ drawer); get_daily_series thêm dòng đối chiếu Σ chi trong ngày = Actual; `sp_CostMonitoringChart` gộp `F2_Working_Date` theo ngày (chống nhân dòng); API `GET /api/cost-monitoring/detail`. |
| 2026-11-07 | `GET /api/cost-monitoring/detail`: đổi tham số `factory` / `category` → `div` / `chart`, cùng mã với `/chart` (PR, MO, Guide × OT, T&SL, RM); response dùng `div` / `chart`. |
| 2026-11-07 | Câu hỏi dự báo ("cứ chi như vậy", "cuối tháng", "có vượt không" về 1 khung): explain_variance đưa "Kết luận nếu cứ chi như hiện tại" (projectedOver / projectedOverFc do code so sánh) + dự báo cuối tháng, tốc độ chi/ngày lên ngay sau dòng FC/Actual; dự báo theo PL ghi rõ "(theo PL)"; rules.md thêm quy tắc BẮT BUỘC trả lời theo projectedEom so với Fluct / FC (ưu tiên hơn "Kết luận dự báo" và 3 dòng tổng hợp). |
| 2026-11-07 | Câu hỏi "có vượt không" chung cả tháng cũng theo dự báo theo tốc độ chi hiện tại: context thêm 2 dòng tổng hợp "Nếu cứ chi như hiện tại – dự báo vượt Fluct: N khung – …" / "– dự báo vượt FC nhưng trong Fluct", tính bằng `CostMonitoringAssessment.of(snapshot, chart)` như `/detail`; dòng PL đổi tên "Dự báo theo PL sẽ vượt (tham khảo)". Thêm `ForecastPrefetchRule` (tự chạy explain_variance cho câu hỏi dự báo: khung cụ thể / ô drawer, không thì div=ALL × T&SL, RM). Rules: số cuối tháng viết "khoảng". `projectedEom` giữ nguyên (không tính lại từ tốc độ đã làm tròn). |
| 2026-11-07 | Thêm `GET /api/cost-monitoring/detail/transactions` và `/detail/transactions/export` (.xlsx, ≤ 50 000 dòng); tách lõi transactions dùng chung với `/detail`; `CostTopItemsRepository.streamLines`. |
| 2026-11-09 | Tên mascot thành cấu hình `assistant.name` (`AssistantProperties` đổi prefix `assistant`, LLM nằm ở nhóm lồng `llm` – key `assistant.llm.*` giữ nguyên). `common.md` dùng placeholder `{{assistantName}}` (PromptBuilder thay khi nạp). Thêm `GET /api/assistant/config` → `{ name }` cho FE. |
| 2026-11-09 | Log thời gian (INFO) để điều tra API chậm: `RequestTimingFilter` gắn `requestId` (MDC) cho `/api/assistant/chat`, `/api/cost-monitoring/detail`; log `rid=` ở bước context / askedMonths / prefetch, từng lần gọi LLM, từng tool, tổng chat; `/detail` log snapshot, loadRatios, countRows / findTotal / findLines, total. Không đổi logic. |
| 2026-11-09 | Tối ưu tốc độ chat Cost Monitoring: (1) `ForecastPrefetchRule` → `ExplainVariancePrefetchRule`, pre-fetch thêm câu hỏi phân tích 1 khung và mọi câu hỏi từ drawer; `PrefetchRule.matches` thêm overload nhận params (default giữ hành vi cũ). (2) `PromptBuilder`: system chỉ còn phần cố định (dòng `Reasoning:` chuyển xuống cuối system), context + câu hỏi chuyển sang user message cuối để dùng KV cache. (3) Rút gọn `rules.md` + `knowledge.md` ~33% token (ước lượng ~10.4k → ~6.9k): gộp quy tắc trả lời vào `rules.md`, bỏ trùng, bỏ 7 ví dụ thừa (13 → 6). |
| 2026-11-10 | Sau lượt test tay 10/11 (92 case): (1) `ChatOrchestrator.answerGuide` xét tháng khác (`plan.extra`) TRƯỚC `mismatch()` – trước đó template tháng khác ("Tháng 9 có gì bất thường?") không bao giờ chạy, qua LLM 25–64 s / HTTP 400. (2) Template mới trong `CostMonitoringLookupAnswers`: `when_exceed` ("khi nào / bao giờ … vượt", ngày dự kiến theo `estimateCrossDay`; hỏi FC / PL mà không nhắc Fluct → LLM), `data_update` (ngày có Actual T&SL / RM, không đoán giờ), `estimate_concept`, `ot_no_data` (OT hỏi theo ngày / khi nào vượt). (3) `get_daily_series` với OT trả "không có số theo ngày" (trước: model đọc Fluct thành chi phí). (4) `ExplainVariancePrefetchRule`: COMPARE chỉ do nêu ≥ 2 khung + câu theo ngày → không pre-fetch explain_variance (prompt ~17–18k token → HTTP 400). (5) Sửa câu tiếng Anh "forecast follow FC". |
| 2026-11-10 | Quy tắc "vượt" duy nhất `CostMonitoringAssessment.exceeds` (số gốc, `>`, giống FE): badge / mode, dự báo vượt (banner, `mainStatus`), ngày dự kiến vượt, status KPI `/detail`, template ngày chưa tới / đã vượt (trước: dự báo và ngày dự kiến so trên số làm tròn 1 chữ số). "khi nào / bao giờ / lúc nào / when" chỉ chuyển LLM khi kèm "vượt / over / exceed". `get_daily_series` thêm `month_end` (chỉ 1 khung mới đến hết tháng); prefetch ≥ 2 khung chỉ đến D + dòng tóm tắt. |
| 2026-11-10 | Trợ lý dùng Estimate (MTD) theo ngày: `get_daily_series` thêm cột Estimate (MTD), chạy đến cuối tháng (ngày chưa tới chỉ có Estimate / Fluct) + dòng Estimate cuối tháng; "Ngày dự kiến vượt Fluct (theo Estimate)" (`CostMonitoringSnapshot.estimateCrossDay` / `CmText.estimateCrossText`, ngày đầu Estimate > Fluct của chính ngày đó, số 1 chữ số) trong context, explain_variance, get_daily_series. Template ngày chưa tới ("ngày 28 chi bao nhiêu") nêu Estimate dự kiến của ngày đó so với Fluct ngày đó. Câu "khi nào / bao giờ / lúc nào / when" → LLM (`UNCERTAIN`), pre-fetch get_daily_series. Thêm rules, knowledge, gợi ý `forecast_over`, 2 case eval. |
| 2026-11-10 | Estimate (MTD): `sp_CostMonitoringChart` thêm `Pace_MTD` = COALESCE(PL, FC) phân bổ theo `WD_All`; `Est_MTD` chỉ từ ngày có Actual cuối (OT không còn Estimate). `CostMonitoringAssessment` dùng `estMonthEnd` khi có (bỏ điều kiện PL > 0), cơ sở mới "FC" (PL trống); so với Fluct ngày cuối tháng. Context `Estimate=` null → "-", PL trống → "(theo FC)"; `/detail` thêm `kpi.estimateNote`. |
| 2026-11-09 | Cost Monitoring tối ưu tiếp: (1) `DailySeriesPrefetchRule` pre-fetch `get_daily_series` cho câu hỏi theo ngày về 1 khung (câu hỏi / drawer); `ExplainVariancePrefetchRule` không chạy nhánh drawer cho câu hỏi theo ngày; tách `CostMonitoringQuestion` (nhận diện bộ phận / loại chi phí / khung). (2) Cache snapshot trong `CostMonitoringSnapshotLoader` theo (month, simuWeek, hôm nay), TTL `cost-monitoring.snapshot-cache-ttl-seconds` (mặc định 180), dùng chung trợ lý và `/detail`. (3) `ScreenModule.buildContext(params, lang, question)` (default giữ hành vi cũ); câu hỏi về đúng 1 khung → context chỉ gửi khung đó (~2.6k → ~0.4k token). |
| 2026-11-09 | `CostMonitoringQuestion.asksOtherFrames`: câu hỏi nêu 1 khung nhưng hỏi khung khác ("khung khác / khung nào / các khung / tất cả / còn … thì sao / other frames / which") → câu hỏi chung (đủ context); thêm case eval tương ứng. `GET /api/cost-monitoring/chart` dùng chung cache snapshot với trợ lý và `/detail`; thêm `refresh=true` cho `/chart`, `/detail` (bỏ qua cache, ghi đè). |
| 2026-11-09 | Thu hẹp `asksOtherFrames`: "tất cả" chỉ tính khi đi với khung / bộ phận / loại chi phí (en: all frames / divisions / cost types); "còn … thì sao" xét phần "…" + ô drawer, ghép được 1 khung thì là câu hỏi 1 khung (context thu gọn + pre-fetch). `EvalCase` thêm `params` tùy chọn (mô phỏng drawer); thêm 2 case eval. |
| 2026-11-09 | Audit log JSONL riêng cho `/api/assistant/chat` (logger `assistant.audit`, `logback-spring.xml`: rolling theo ngày, giữ 90 ngày, async, UTF-8, không vào log chung): 1 dòng / request gồm rid, userId (`X-Employee-Id`), params, câu hỏi, câu trả lời, lỗi, thời gian từng bước, từng lần gọi LLM (ms, tokens, finishReason), tool, model, reasoningEffort. Config `assistant.audit.enabled` / `assistant.audit.dir`. `LlmResponse` thêm `completionTokens`; `AssistantExceptionHandler.codeOf`. |
| 2026-11-09 | Audit log thêm field `source` (`"chat"` / `"eval"`); `ChatOrchestrator.chat(request, userId, source)`, eval truyền `"eval"`. |
| 2026-11-09 | API admin xem audit log `GET /api/admin/assistant-logs` (list, `/{rid}`, `/stats`, `/export` .xlsx), chỉ ADMIN theo `X-Employee-Id`; đọc file JSONL theo khoảng ngày (≤ 92 ngày), không DB. Code: `assistant/core/audit/admin/`. |
| 2026-11-09 | Cost Monitoring – chất lượng trả lời (từ audit log): (1) `ExplainVariancePrefetchRule` pre-fetch `div=ALL` (T&SL + RM, hoặc cost trong câu hỏi) cho câu hỏi tổng quan / so sánh / "bộ phận, khung nào … nhất". (2) `CostMonitoringAssessment.projectedPctOfFluct` → "Dự báo bằng % Fluct" trong explain_variance và dòng tổng hợp context; `ALL` thêm dòng xếp hạng bộ phận. (3) `get_top_items` thêm "Tổng top N" (K$ + % của Actual) mỗi danh sách. (4) `rules.md`: định nghĩa bất thường (a) dự báo vượt Fluct/FC → (b) đã vượt Fluct → (c) ngày / khoản đột biến, cấm "không có bất thường" khi có khung dự báo vượt; xếp hạng theo % dự báo so với Fluct; câu hỏi dự báo luôn nêu cả Fluct và FC; không tự tính % / tổng. (5) `eval.json` thêm 3 case. |
| 2026-11-09 | `explain_variance` thêm chế độ tóm tắt cho `div=ALL` (tham số ẩn `summary`): mỗi khung 1 dòng + xếp hạng gọn, ≤ 1200 ký tự / loại chi phí. Pre-fetch câu hỏi tổng quan dùng chế độ này (tổng ≈ 1.5k token thay vì tối đa 2 × 5000 ký tự). Câu hỏi dự báo / model tự gọi `div=ALL` vẫn bản đầy đủ. `rules.md`: bản tóm tắt không có (c) ngày / khoản đột biến thì không nhắc. |
| 2026-11-09 | Pre-fetch câu hỏi dự báo không nêu bộ phận / nêu ≥ 2 bộ phận (`div=ALL`) cũng dùng chế độ tóm tắt (`summary=true`). Model tự gọi `div=ALL` vẫn bản đầy đủ. |
| 2026-11-09 | Model bỏ qua dữ liệu pre-fetch (audit 13:20–13:22): thêm hợp đồng chung `ScreenModule.answerGuide` → `AnswerGuide(conclusion, toolsSufficient, intent)`. `PromptBuilder` chèn khối kết luận ngay trước "Câu hỏi:"; `LlmClient.chat(…, toolChoice)`, `ChatOrchestrator` gửi `tool_choice: "none"` khi `toolsSufficient` và mọi tool pre-fetch ra kết quả (vẫn trả `tool_calls` → không chạy, content rỗng → gọi lại không gửi tools). Cost Monitoring: `CostMonitoringAnswerGuide` (overview / ranking / forecast_all có khối KẾT LUẬN; forecast_one chỉ cấm tool); `ExplainVariancePrefetchRule.plan` (Intent + Plan) dùng chung. Audit: `prefetchTools[].output` (≤ 2000 ký tự), `answerIntent`, `forcedConclusion`, `toolChoice`. `eval.json` thêm 3 case. |
| 2026-11-09 | Tinh chỉnh sau audit 13:43–13:47 (chậm 24–31s do câu trả lời dài 360–460 token; tools vẫn gửi đủ + `tool_choice: "none"`, không retry). `CostMonitoringAssessment.projectedOverPct` ("Vượt Fluct %" = % Fluct làm tròn − 100) và `BY_PROJECTED_PCT_DESC` (sắp theo % 1 chữ số, hòa thì theo K$); `CmText.pct1` / `signedPct1` / `versus` / `projectedBrief`; % dự báo hiển thị 1 chữ số trong explain_variance (đầy đủ + tóm tắt), context, KẾT LUẬN. KẾT LUẬN: chỉ ghi nhóm có khung (mọi nhóm rỗng → 1 dòng khẳng định), ranking thêm "Dự báo vượt Fluct nhiều nhất theo K$", chỉ thị trả lời ngắn (mỗi khung 1 dòng, ≤ 1 câu kết, không bảng). `rules.md`: cấm "+X%" với X là % bằng; định dạng trả lời ngắn khi có KẾT LUẬN. `eval.json` cập nhật + thêm 1 case. |
| 2026-11-09 | Thống nhất "dự báo vượt": định nghĩa CHÍNH = PL Estimate (`estMonthEnd`; không PL thì Act + Fluct / N × (N − D)), PHỤ = tốc độ chi hiện tại (chỉ câu "cứ chi như vậy"). `CostMonitoringAssessment`: `estimateEom / estimateOver / estimateOverFc / estimatePctOfFluct / estimateOverPct / estimateBase`, `estimateWillExceed`, `alreadyOver`, `projectionsDisagree`, `BY_ESTIMATE_PCT_DESC`. `/chart`: `charts[i].forecast` (`CostChartForecastDto`: `status`, `actualPctOfFluct`, `estimate*`, `projected*`) qua `CostChartForecasts`; `/suggestions` dùng chung `CostChartForecasts.status`. Context: dòng tổng hợp chính theo PL Estimate + dòng phụ "Theo tốc độ chi hiện tại"; explain_variance: dòng "Dự báo cuối tháng (CHÍNH…)" trước dòng tốc độ chi; tóm tắt / xếp hạng theo dự báo chính. `ExplainVariancePrefetchRule.Plan.atCurrentRate`; KẾT LUẬN theo dự báo chính (+ ghi chú khi 2 cách trái chiều), câu "cứ chi như vậy" theo tốc độ chi; `forecast_one` cũng có KẾT LUẬN 1 dòng. `rules.md`, `knowledge.md`, `eval.json` (+2 case), mục 6 `/chart`, mục 11. |
| 2026-11-09 | Sửa sau audit 15:14–15:15 ("Hôm nay có gì bất thường?" trả "không có khung nào vượt" dù prefetch có 4 khung dự báo chính vượt; prompt 15.4k / 16.4k token). `CostMonitoringAssessment.mainStatus()` là hàm trạng thái DUY NHẤT (`/chart`, `/suggestions`, context, KẾT LUẬN); PL ≤ 0 cũng coi là trống → dự báo theo nhịp Fluct. KẾT LUẬN: câu mở đầu cố định do code đếm ("Có N khung dự báo vượt Fluct …"), nhãn cơ sở theo `estimateBase` thực tế (trước ghi cứng "theo PL"); `forecast_one*`: cụm bắt buộc nêu cả vượt Fluct và vượt FC; intent mới `why` (khối nguyên nhân, Ratio dương không phải nguyên nhân). `PromptBuilder.reasoningLine` cố định `low`. Audit: `conclusion`, `promptChars`, `estimatedPromptTokens`; WARN khi prompt ước tính / thực tế > `assistant.llm.prompt-token-warn` (14000). `rules.md`: nguồn nguyên nhân "vì sao vượt", Ratio dương; câu "cứ chi như vậy" nêu cả Fluct và FC. `eval.json`: cập nhật 2 câu bất thường + 2 case mới. |
| 2026-11-09 | Câu trả lời template không gọi LLM (LM Studio log: gpt-oss-20b low vẫn trả "không có bất thường" dù KẾT LUẬN / prefetch có 4 khung dự báo vượt, reasoning "We have no anomalies flagged"). Hợp đồng chung: `AnswerGuide` thêm `directAnswer` + `suggestions`; `ChatOrchestrator` tính `answerGuide` ngay sau validate, có `directAnswer` và `assistant.template-answers.enabled` (mặc định `true`) → trả luôn (qua `AnswerPostProcessor`), không context / pre-fetch / LLM / suất LLM. `AssistantChatResponse` thêm `suggestions` (NON_EMPTY). Audit thêm `answerSource` (`llm` / `template`), template: `llmCallCount = 0`, `toolChoice = null`. Cost Monitoring: `CostMonitoringAnswerTemplate` render `overview`, `ranking`, `forecast_all`, `forecast_one` (+ `_current_rate`) từ cùng danh sách khung với KẾT LUẬN (`CostMonitoringAnswerGuide.frames`; tiêu đề nhóm markdown qua tham số `md`), loại trừ câu hỏi nguyên nhân / vật tư / theo ngày / tháng trước / hỏi kèm khung khác (`templateEligible`). `ExplainVariancePrefetchRule.plan`: "vì sao …" về 1 khung → `why` trước nhánh dự báo. `openingSentence`: câu khẳng định thêm "cuối tháng"; câu "cứ chi như vậy" đếm cả khung đã vượt thực tế (trước đây có thể ra "Có :"). Eval: `EvalCase.llmCallCount` (tùy chọn), `EvalResult` thêm `llmCallCount` / `answerSource` / `llmCallCountMismatch`; `ChatOrchestrator.chatWithTrace(request, trace)` (tên riêng, tránh mơ hồ overload với `chat(request, String userId)`); 14 case `eval.json` kỳ vọng `llmCallCount: 0`. |
| 2026-11-09 | Cost Monitoring – phân loại intent lại (`CostMonitoringIntentClassifier`): chuẩn hóa câu hỏi (chữ thường, bỏ dấu, gộp khoảng trắng), từ khóa không dấu khớp nguyên từ; intent mới `compare` (≥ 2 khung, "so sánh", "vs", "với", "chart nào", "bên nào", "tốt hơn", "tệ hơn"); `ranking` = "nhất" / "xếp hạng" (bỏ khi hỏi vật tư / theo ngày); ưu tiên why > compare > ranking > forecast > overview; không còn mặc định overview ("so sánh" không còn là overview). Template chỉ khi khớp chắc chắn đúng 1 intent template (không "đánh giá", "so sánh", "tốt", "nên", "tại sao / vì sao", không khớp nhiều intent). `compare` đi LLM với khối "[KẾT LUẬN – so sánh …]" cho đúng các khung được hỏi (% đã dùng, tiến độ, dự báo chính so với Fluct / FC K$ và %, rủi ro, "Khung tốt hơn theo dự báo chính", chênh < 1 điểm % → tương đương); pre-fetch ≤ 2 khung từng khung bản đầy đủ. `CostMonitoringAssessment.estimateOverFcPct` / `actOverFcPct`. `AnswerGuide.intentMatch` + `AnswerGuide.matchOnly`; audit field `intentMatch`. Template: tiêu đề nhóm ngắn, không in hoa; dòng cuối theo cơ sở dự báo thực tế ("chưa có PL nên dự báo theo nhịp Fluct"…). `assistant.llm.prompt-token-warn` mặc định 13000, log WARN kèm `intent`. Eval: `EvalCase.answerSource` / `answerIntent`, `EvalResult.mismatches`; thêm 3 case (so sánh PRESS vs MOLD T&SL → llm; "bô phận nào … bất thường nhất" → ranking; "đánh giá chart PRESS RM" → llm). |
| 2026-11-10 | Cost Monitoring – nâng cấp từ audit log 2026-11-09 / 2026-11-10 (câu tra cứu qua LLM 8–39 s, 3 câu sai số: "máy nào" trả tên khung, cộng cost center T&SL + RM, Category tự cộng từ top vật tư). (1) `AnswerPostProcessor.normalizeTypography`: gạch nối U+2010 / U+2011 → `-`, khoảng trắng không ngắt → dấu cách, `6.8 %` → `6.8%`. (2) `CostMonitoringLookupAnswers` (template, chạy trước phân loại intent): `top_detail` (máy / cost center / Category, mỗi khung xếp riêng, máy chỉ T&SL), `top_item` (+ đơn giá TB khi hỏi "mắc / đắt"), `top_day`, `remaining_budget` (ngày lịch + ngày làm việc `WD_All`), `anomaly_today` (ghép tổng quan tháng dạng gọn `compactOverview`); truy vấn từng khung song song. (3) `TopItemsPrefetchRule`: pre-fetch `get_top_items` cho câu vật tư / máy / cost center / Category còn qua LLM (`tool_choice: "none"`, 1 lần gọi LLM). (4) `CmText.clean` gộp khoảng trắng (Category "PR   CT   CT2"). Test: `AnswerPostProcessorTypographyTest`, `CostMonitoringLookupRoutingTest`; `eval.json` thêm 11 case. |
| 2026-11-10 | Sửa sau bộ test AI 52 câu (`ai-test-suite_20261110_0926.json`, chạy trên bản build chưa có commit 77eb17d). Core: (1) `PromptGuard` – câu đòi in / bỏ qua hướng dẫn hệ thống trả lời từ chối ngay (answerIntent `prompt_guard`, không gọi LLM); câu trả lời chép nguyên văn ≥ 2 dòng dài của system prompt bị thay bằng câu từ chối; câu hỏi tiếng Anh rõ ràng (không có chữ có dấu, ≥ 2 từ chức năng tiếng Anh) trả lời tiếng Anh dù `lang=vi`. (2) Sau `MAX_TOOL_ROUNDS` vòng tool, lần gọi LLM cuối không gửi tools (`tool_choice` none) → hết LLM_EMPTY do model gọi tool mãi. Cost Monitoring: (3) ô drawer nhận thêm tên `div` / `cost` (ngoài `factory` / `category`). (4) "Chủ nhật" không còn khớp "nhất" (xếp hạng); `DailySeriesPrefetchRule` nhận "hôm qua / hôm kia / Chủ nhật / Thứ Hai…"; tổng quan + "hôm qua" vẫn ghép template ngày gần nhất. (5) OVERVIEW thêm "nguy cơ / rủi ro / risk" và "tình hình / tổng quan / overview" (không hỏi vật tư / máy / Ratio / Fluct / theo ngày). (6) `RatioTrendPrefetchRule`: "target … nâng / hạ", "Ratio … thay đổi / tăng / giảm". (7) `compare_previous_month` thêm dòng "[Chênh tháng này − tháng trước]" (FC, Fluct, Actual cùng kỳ K$ / %, kết luận). (8) Cột thứ của `get_daily_series` / `get_ratio_trend` viết đầy đủ ("Thứ Ba", "Chủ nhật"). (9) `rules.md`: máy ≠ bộ phận, máy / vật tư theo 1 ngày không có số, top N đủ dòng + đủ cột, giao danh sách chỉ trong top N, kèm thứ, chào / ngoài phạm vi / không lộ hướng dẫn, "vì sao thấp hơn target" khi thực tế không thấp. `eval.json` +9 case. |
| 2026-11-10 | Sửa sau lần chạy bộ test thứ 2 (`ai-test-suite_20261110_1012.json`: 33 đạt / 13 một phần / 6 sai). Core: `PromptGuard.isControlText` – content là token điều khiển của model (vd "commentary to=functions?") → gọi lại 1 lần không gửi tools, vẫn lỗi thì LLM_EMPTY. Cost Monitoring – template mới trong `CostMonitoringLookupAnswers` (không gọi LLM): `day_spend` (chi 1 ngày cụ thể: hôm qua / hôm kia / Chủ nhật / Thứ Hai… (khớp trên câu còn dấu, "thứ tự" không tính) / ngày N / N/M; mỗi khung chi trong ngày, "chưa có số" khi sau mốc actual – RM chậm 1 ngày), `top_detail` / `top_item` theo đúng 1 ngày (tra DB from = to = ngày đó, % so với chi trong ngày), `remaining_days`, `greeting`, `common_item` (mã chung trong top 50 mỗi khung); "top N" / "N máy" lấy đúng N dòng (≤ 20), danh sách 1 khung luôn có số lượng. `CostMonitoringAnswerGuide`: tiền đề sai cho câu "vì sao … thấp hơn / vượt" (answerIntent `why_premise`, template); "tháng trước có gì bất thường / tình hình tháng trước" → template tổng quan tháng trước (tháng đã kết thúc). `compare_previous_month` so ở ngày có actual mới nhất của chính khung (RM). `ExplainVariancePrefetchRule`: "vật tư / Category nào làm tăng / giảm so với tháng trước" → pre-fetch explain_variance. `DailySeriesPrefetchRule`: "xu hướng chi", "diễn biến"; "may nao / top may" (không dấu) không còn bị coi là câu hỏi theo ngày. "pr" = PRESS. Template dự báo: khung chưa có Actual (OT) nói rõ lý do. `rules.md` (xu hướng theo ngày), `knowledge.md` (chọn tool cho vật tư tăng so tháng trước), `common.md` (ví dụ câu ngoài phạm vi). `eval.json` +10 case; bộ test bổ sung `docs/assistant/ai-test-cases-extra.json` (35 câu). |
| 2026-11-10 | Sửa sau lần chạy thứ 3 (`ai-test-suite_20261110_1111.json` 52 câu: 46 đạt / 4 một phần / 2 sai; `ai-test-suite_20261110_1107.json` 35 câu mới: 24 đạt / 6 một phần / 5 sai). **Nhiều người dùng:** `AssistantRateLimiter` khóa theo mã nhân viên (`X-Employee-Id`, không có thì IP) thay vì chỉ IP; 2 hạn mức cấu hình `assistant.rate-limit.per-minute` (mọi request, mặc định 60) và `llm-per-minute` (chỉ request gọi LLM, mặc định 15 – câu trả lời template không tính). `LlmConcurrencyLimiter`: hết suất thì xếp hàng FIFO tối đa `assistant.llm.queue-timeout-seconds` (30) với `assistant.llm.max-queue` (16) người chờ, thay vì trả 503 ngay. **Core:** `PromptGuard.isOffTopicTask` (soạn email / thư / văn bản / dịch / code → từ chối, answerIntent `off_topic`). `common.md`: xưng "mình" (hỏi "bạn là ai"), câu hỏi theo người / theo tuần. **Cost Monitoring – template mới:** `why_frame` ("vì sao X vượt / dự báo vượt": chi so với tiến độ, phần vượt = target bị hạ + chi vượt FC, Ratio đúng chiều, 3 ngày chi lớn nhất, khoản ≥ 10% Actual, dự báo chính; câu có Ratio / tháng trước / vật tư vẫn qua LLM), `prev_month` (so 1 khung với tháng trước: Actual cùng kỳ, FC, Fluct, kết quả tháng trước), `trend` (% Fluct đã dùng so với % thời gian, tốc độ, ngày cao / thấp nhất, nửa đầu / nửa sau), `frame_value` ("X bao nhiêu": Actual, FC, Fluct, PL), ngày trong tháng nhưng chưa tới → "chưa tới", "còn bao nhiêu tiền" → `remaining_budget`. `RatioTrendPrefetchRule`: "vượt / dưới / trong Fluct" không còn bị hiểu là câu hỏi xu hướng Fluct. `eval.json` +7 case. |
| 2026-11-10 | Sửa sau bộ test AI 52 câu (`ai-test-suite_20261110_1429.json`): (1) `CostMonitoringAssessment`: tiến độ, ngày còn lại, dự báo theo Fluct, ngân sách/ngày tính theo ngày actual của CHÍNH khung (RM trễ 1 ngày) – trước đây PRESS RM "29.3% Fluct sau 26.7% thời gian → chậm hơn tiến độ -3.7 K$", dự báo thiếu 1 ngày Fluct; ảnh hưởng `/chart` `forecast.status`, `/detail`, `/suggestions`, trợ lý. `remaining_budget` chia theo số ngày còn lại của từng khung. (2) Template `item_change` ("vật tư / Category nào làm X tăng / giảm so với tháng trước": tháng này, cùng kỳ, chênh K$). (3) `frame_status`: "X thì sao / thế nào / tình hình X" 1 khung → tóm tắt tính sẵn (không "đánh giá / phân tích / tháng trước"). (4) Câu trả lời "vì sao" / xu hướng: dòng dự báo có nhãn "Dự báo:" (trước là gạch đầu dòng lẻ). Test: `CostMonitoringAssessmentLagTest`, routing `item_change`; `eval.json` +3 case. |
| 2026-11-10 | Sửa sau bộ test 56 case (`ai-test-suite_20261110_1455.json`): (1) `item_change` nhận cả "vì sao … tăng / giảm so với tháng trước" (câu đầu nêu chiều tổng thực tế – ext-45 LLM nói MOLD RM tăng trong khi giảm -5.86 K$) và chiều máy (chỉ T&SL) / cost center. (2) Template `week_spend` ("tuần này / tuần trước", Thứ Hai → Chủ nhật theo hôm nay; ext-26 LLM lấy 01/11–07/11). (3) `target_change` ("vì sao Fluct bị hạ", "target được nâng hay hạ"): Ratio đầu tháng → mới nhất, mỗi khung Fluct − FC và so với đầu tháng (ext-53 LLM nói Ratio +3.6% làm Fluct thấp hơn FC). (4) `spike_days` ("có ngày nào đột biến"): ngưỡng ≥ 2 lần TB các ngày có chi khác và ≥ 1.0 K$. (5) `PromptGuard`: từ chối câu hỏi API key / mật khẩu / cấu hình kết nối không gọi LLM. (6) `explain_variance`: cột so cùng kỳ ghi rõ "chênh chia Actual tháng này (tỷ trọng, KHÔNG phải % tăng)". Test: `PromptGuardCredentialTest`, routing week / spike / item_change; `ai-test-cases-extra.json` +9 case (ext-57 → ext-65). |
| 2026-11-10 | Sửa sau bộ test 65 case (`ai-test-suite_20261110_1546.json`): (1) `already_over` ("X đã vượt FC rồi à / vượt chưa"): Actual so với Fluct / FC thực tế + dòng Dự báo (ext-12 LLM bỏ dự báo vượt FC). (2) `no_person` ("ai là người chi nhiều nhất"): dữ liệu không ghi theo người (ext-30 LLM trả "Bộ phận Press 223 K$", cộng T&SL + RM). (3) Tổng quan tháng đã qua nhận "tháng 9", "tháng 09/2026" (trước chỉ "tháng trước"; ext-17 qua LLM 34 s). (4) `frame_status` nhận "đánh giá / nhận xét" 1 khung, thêm ngân sách còn lại mỗi ngày so với tốc độ chi và kịch bản giữ tốc độ (ext-51 LLM nói "đúng tiến độ", "ngân sách vẫn đủ" khi cần giảm 12%); `eval.json` case "đánh giá chart PRESS RM" đổi sang template. (5) `spike_days` bội số làm tròn xuống (1.94 không hiện "2.0 lần"); `item_change` câu "vì sao" không lặp tên khung / dòng tổng. (6) `CostTopItemsRepository`: cache 5 phút cho top / sum / total (bản sao mỗi lần trả). `eval.json` +3 case, `ai-test-cases-extra.json` ext-66 → ext-72. |
| 2026-11-10 | Câu hỏi nhắc đúng 1 tháng khác ("Tháng 9 có gì bất thường?"): `ChatOrchestrator` trước đây bỏ qua `answerGuide` khi `QuestionMonthDetector` thấy tháng khác -> luôn LLM (ext-17 / ext-68: 35–48 s). Thêm `ScreenModule.answerGuideForOtherMonth` (default null); Cost Monitoring trả template tổng quan / kết quả tháng đó (`CostMonitoringAnswerGuide.otherMonth`). Nhiều tháng / lệch tháng vẫn LLM. Cập nhật kỳ vọng ext-12, ext-17, ext-26, ext-51 trong `ai-test-cases-extra.json`. |
| 2026-11-11 | Sửa sau bộ test 123 case (`ai-test-suite_20261111_0849.json`): thêm `CostMonitoringManagerAnswers` (chạy đầu tiên, template cho câu quản lý: tóm tắt / báo cáo giám đốc, ok hay không, cần chú ý, báo cáo khung nào, tổng dự kiến 3 bộ phận, tổng cần tiết kiệm, bộ phận đáng lo, what-if x%, độ tin cậy dự báo, badge %, dự báo so với hôm qua, N tháng gần đây, toàn nhà máy so với cùng kỳ, từ chối duyệt target / xuất file, không có người phụ trách / dữ liệu sản lượng). Lookup: `when_exceed_fc`, `week_compare`, `trend` 2–3 khung, `remaining_budget` nhận "phải giảm chi bao nhiêu" và ghi K$/ngày cần giảm; spike 1 khung không ghi "1/1 khung". `fold`: "nhà máy" ≠ "máy". Template dự báo 1 bộ phận thêm dòng thực tế + ngày dự kiến vượt. `rules.md`: mục câu hỏi cấp quản lý khi đi LLM. |
| 2026-11-11 | So sánh 2–3 khung (intent `compare`, không hỏi vật tư / tháng trước / nguyên nhân / "nên"): trả lời template `CostMonitoringAnswerGuide.compareTemplate` (mỗi khung 1 dòng: % đã dùng, tiến độ, dự báo so với Fluct / FC; kết luận khung tốt hơn theo % Fluct dự báo), không pre-fetch / LLM. Lý do: "hôm nay Press t&sl so sánh Mold t&sl" qua LLM với 2 `explain_variance` bản đầy đủ → prompt quá lớn, LLM lỗi, FE báo "mất kết nối". |
| 2026-11-11 | `ai-test-cases-extra.json`: 184 case (thêm 61, nhóm 35–39: so sánh khung, biến thể câu quản lý vi / en, định tuyến không bắt nhầm, tra cứu mới, tháng đã kết thúc); cập nhật kỳ vọng 46 case cũ (ngày tương đối thay ngày cứng, bỏ số cứng lỗi thời, kỳ vọng template mới). What-if nhận thêm "cuts / reduces / lowers". |
| 2026-11-11 | Audit 11/11: LLM server treo từ 09:41 (mọi câu cần LLM chờ đủ 170 s → LLM_ERROR); câu so sánh trước template bị LLM_EMPTY với prompt ~17.8k token (Context Length 16384). Core: `LlmCircuitBreaker` – `assistant.llm.circuit-failure-threshold` (mặc định 2) lỗi LLM liên tiếp → trong `circuit-open-seconds` (60) trả 503 LLM_ERROR ngay, hết hạn cho 1 request thử. Cost Monitoring: template `identity` ("Bạn là ai", dùng `assistant.name`) và `ot_value` (OT chỉ có FC / Fluct). |
| 2026-11-11 | Test 1303 (184 case, 174 template / 10 LLM, không lỗi). Core `PromptGuard.effectiveLang`: thêm từ chức năng tiếng Anh (should, if, with, by, to, compare, last, months, over, export, today…) – "Compare … with …", "What should I watch today?", "Export to PDF"… trước bị trả lời tiếng Việt. Cost Monitoring: manager `division_spend` ("Bộ phận nào chi nhiều nhất" – tổng Actual T&SL + RM theo bộ phận; trước LLM trả "PRESS RM"); câu có "tuần này / tuần trước" không vào template manager (trước "So với tuần trước T&SL các bộ phận…" bị `total_forecast`); "toàn nhà máy … thế nào" → `exec_summary`. Compare template: drawer + "so sánh với MOLD" thêm khung drawer; "vì sao X tệ hơn / tốt hơn Y" → template kèm kiểm tra tiền đề theo % Fluct (+ ghi K$ vượt nếu xếp ngược); nhãn tiến độ "sát tiến độ, hơi nhanh / chậm" khi ON_PACE nhưng chênh ≠ 0. Lookup: "Fluct / FC … cuối tháng là bao nhiêu" → `frame_value`; `already_over` nhiều khung có câu kết luận đầu, có ngày dự kiến vượt; nhãn "TB các ngày có chi khác". Classifier: "continues like this / same pace / current pace" = theo tốc độ hiện tại. |
| 2026-11-11 | `ai-test-cases-extra.json`: thêm nhóm 40 "Lãnh đạo – văn nói đời thường" (ext-185…214, 30 câu: từ lóng "căng / cháy ngân sách / đốt tiền / xài / kéo về", không dấu, lẫn Anh – Việt, câu mơ hồ "ông nào", câu đòi quyết định thay, câu nối tiếp khi mở drawer). Tổng 214 case. |
| 2026-11-11 | Test 1440 nhóm 40 (văn nói lãnh đạo): ~11/30 đạt, nhiều câu qua LLM kết luận sai ("không khung nào có vấn đề", "Guide ổn", liệt kê khung dự báo vượt là "đang đỏ", ngân sách/ngày = Fluct / 30). Manager thêm `spend_check` ("tiêu hoang / đốt tiền / cao vậy": theo tiến độ + dự báo + Fluct so với FC), `red_frames` ("khung nào đỏ": chỉ Actual > Fluct, kèm nhóm "sắp đỏ"), `status_vs_prev` ("tháng trước có đỡ hơn", "lại vượt như tháng trước": dự báo tháng này cạnh kết quả tháng trước); `division_spend` thêm dự báo so với Fluct theo bộ phận + "ông nào / bên nào / chi đậm". Từ khóa văn nói: attention ("căng", "đáng lo", "nên làm gì trước"), short_status ("ok ko", "ổn không", "có sao không", "cháy ngân sách", "overall"), exec_summary ("báo sếp", "tình hình sao rồi"), saving_total ("vượt thì vượt bao nhiêu"), badge ("cái số 108% là sao"). Lookup: "siết / kéo về / xài được" → remaining_budget, "có gì lạ" → anomaly, "đường nét đứt" → estimate_concept. `CostMonitoringQuestion`: nhận "MO" là MOLD khi đi kèm loại chi phí hoặc cạnh bộ phận khác ("PR với MO"). rules.md: mục "Văn nói đời thường" (cấm kết luận ổn vì Actual < Fluct cả tháng, "đỏ" chỉ khi Actual > Fluct, chép đúng theo PL / FC). |
| 2026-11-11 | Test 1459: nhóm 40 đạt 30/30 (tất cả template, 1–2.6 s); ext-132…139 lỗi INTERNAL trong ~16 s (14:50) không có dòng audit, cùng loại câu chạy lại 14:56 vẫn đúng → nghi do backend đang nạp lại code (cần xác nhận bằng log console "Assistant: unexpected error"). `CostMonitoringManagerAnswers.guide`: bắt lỗi ở bước phân loại (`kind`) → đi luồng cũ thay vì 500. |
| 2026-11-11 | Chi tiết vật tư (dòng xuất kho CostTool / CostRm): `CostMonitoringItemAnswers` (template, chạy sau manager, trước lookup) – `item_most_issued` (xuất / mua nhiều LẦN nhất: lần, ngày, SL + đơn vị, K$, đơn giá TB), `item_when` (1 vật tư theo mã / tên hoặc vật tư xuất nhiều nhất: top ngày, thứ hay xuất, các tháng trước, nhịp cả tháng), `item_price` (1 vật tư: đơn giá theo tháng so với TB 3 tháng trước, dao động trong tháng; không nêu vật tư: các mã đổi giá ≥ 10% xếp theo K$ ảnh hưởng), `item_anomaly` (tăng giá ≥ 20%, xuất ≥ 2 lần nhịp 3 tháng, mã mới ≥ 0.5 K$, dòng ≥ 1 K$ / bản quyền). Tool LLM mới `get_item_insight(div, cost, mode, code)` dùng chung phần tính. Repository: `itemStats` / `itemMonthly` / `itemDaily` (đơn giá = Amount / Qty dòng dương, cache 5 phút). knowledge.md: hướng dẫn tool. Test case nhóm 41 (ext-215…230). Đơn giá có thể là giá bình quân kho, UsedDate là ngày xuất – không phải ngày đặt mua (cần xác nhận). |
| 2026-11-11 | Test 1622 nhóm 41 (16/16 trả lời, số kiểm tra khớp): "tool / dụng cụ" → chỉ T&SL (trước lấy cả thép RM); đơn giá < 1 $ hiện 4–6 chữ số (trước "0.06 → 0.06 (+11.2%)"); "thường xuất vào thứ …" cần ≥ 2 ngày cùng thứ; most_issued thêm dòng mã lớn nhất theo K$; anomaly gộp nhiều dấu hiệu của 1 vật tư thành 1 dòng, "xuất tăng vọt" chỉ cho vật tư xuất đều (≥ 3 lần / 3 tháng, ≥ 2 lần tháng này) và phần vượt nhịp ≥ 0.3 K$ (trước 97 điểm), mã "-RX" ghi là biến thể của mã gốc; nạp dữ liệu các khung song song (price_changes lần đầu 11 s). |
| 2026-11-11 | Chi tiết vật tư theo tháng trong câu hỏi: "tháng trước", "tháng 9", "T10/2026"… (`QuestionMonthDetector`) → tính cho tháng đó (nền = 3 tháng trước tháng đó), dòng đầu ghi "Tháng yyyy-MM – theo tháng trong câu hỏi"; "so với tháng trước / cùng kỳ" vẫn là tháng đang xem; tháng tương lai → luồng cũ. Trước: luôn dùng tháng đang xem trên màn hình. Test ext-231…234. |
| 2026-11-11 | item_price 1 mã đổi dạng theo phản hồi người dùng: "**Tên (Code)** (KHUNG): tháng 11 là **278.49 $/ST**, tăng +1.0% so với tháng 10 (275.72), tăng liên tục 4 tháng (+3.3% so với tháng 8)." + chuỗi giá 1 dòng "08: 269.61 (36 ST) · … · 11 đến 10/11: 278.49 (18 ST)". Không còn "ổn định ±x% so với TB 3 tháng" khi có xu hướng liên tục (≥ 3 tháng). Nghiệp vụ xác nhận: đơn giá = giá bình quân kho (đầu kỳ / cuối kỳ), không phải giá mua – ghi chú / knowledge.md bỏ "(cần xác nhận)". |
| 2026-11-11 | Test 1643 + phản hồi "chưa thấy mục đích của 1 AI" (chỉ liệt kê số): mọi câu trả lời chi tiết vật tư thêm **Nhận định** tính bằng code – most_issued: nhóm xuất nhiều lần chiếm bao nhiêu % chi phí khung, tiền tập trung ở mã nào → nên xem nhóm nào trước; item_when: xuất nhanh / chậm / đúng nhịp 3 tháng (±30%), xuất dồn 1 ngày (≥ 40%); item_price 1 mã: tăng / giảm đều k tháng → lượng xuất tháng này tốn thêm bao nhiêu K$, có đáng lo không; price_changes: tác động ròng của giá so với phần vượt Fluct của khung → giá có phải nguyên nhân chính; anomaly: số mục, giá trị liên quan, loại nhiều nhất, khung tập trung, "Nên làm" theo loại. Sửa ext-232 / 233: câu có tên tháng ("tháng 9", "tháng 10") đi nhánh `answerGuideForOtherMonth` không gọi `CostMonitoringItemAnswers` → qua LLM sai ("275 đ/ST", "không có dữ liệu"); nay `otherMonth` gọi item trước. |
| 2026-11-11 | **Câu hỏi theo khoảng nhiều tháng** (test: "tool nào xuất nhiều nhất trong 3 tháng" trả số 01/11–10/11 – mọi template chỉ tính tháng đang xem; "từ tháng 8 đến 10" / ≥ 2 tháng khác bỏ hết template → LLM). Lõi: `QuestionMonthDetector.range` / `MonthRange` (N tháng, N tháng trước, quý, từ tháng X đến Y, từ đầu năm…), `MonthPlan.range`, `ScreenModule.answerGuideForRange`, `ChatOrchestrator` gọi template theo khoảng trước LLM, `rangeNote` cho LLM; "N tháng trước" không còn bị hiểu là "tháng trước". Cost Monitoring: `item_most_issued` trên cả khoảng (dòng đầu "Khoảng yyyy-MM → yyyy-MM"), `CostMonitoringRangeAnswers` (`range_top_item`, `range_top_detail`, `range_summary` + Nhận định), audit `intentMatch` có `range=…`. `common.md`: quy tắc trả lời theo từng tháng. `eval.json`: 6 câu khoảng. |
| 2026-11-11 | Eval cost-monitoring 75/75: "chi tiết những bất thường" (không nêu vật tư) → tổng quan khung rút gọn + vật tư cần kiểm tra (`CostMonitoringAnswerGuide.withOverview`, `CostMonitoringItemAnswers.mentionsItem`); chân trang item_anomaly đổi "không kết luận sai phạm" → "chưa khẳng định có sai phạm" (trùng từ khóa chặn "KẾT LUẬN"); frame_status ghi "yếu tố chính của dự báo" thay "nguyên nhân chính"; xuất nhiều lần nhất ở RM không gọi thép là "vật tư tiêu hao"; eval #22 (compare = template), #54 (không phụ thuộc số liệu tháng). |
| 2026-11-12 | Hồi quy sau luồng khoảng: "3 tháng gần đây PRESS T&SL có tháng nào vượt?" (ext-113, 151–153) bị `range_summary` chặn trước template `multi_month` → `CostMonitoringAnswerGuide.range` gọi `CostMonitoringManagerAnswers.multiMonthGuide` (N tháng gần đây / qua / trước, không hỏi chi tiết) trước `CostMonitoringRangeAnswers`. Eval: case "3 tháng gần nhất" đổi sang `multi_month`, thêm "Trong 3 tháng PRESS T&SL…" (`range_summary`) và "3 tháng gần đây có khung nào vượt?" (77 case). Test case thủ công: thêm nhóm 42 (khoảng nhiều tháng, ext-235–255) và 43 (sửa sau eval, ext-256–259) vào `ai-test-cases-extra.json`; bản sao case vật tư vào `ai-test-cases-item-detail.json`; cập nhật ext-113, ext-225. |
| 2026-11-12 | Sửa theo test FE 0758 (259 case) + 0804: (1) **Hiệu năng khoảng nhiều tháng**: truy vấn các khung song song (warm) ở `range_top_item` / `range_top_detail` / item_most_issued theo khoảng / multi_month; `findTopItems` / `findTopCostCenters` lấy kèm tổng khung (cột `TotalK` = `SUM(SUM(Amt)) OVER ()`) và `sumByCategory` nạp sẵn cache `findTotal`; cache repository 6 giờ cho kỳ đã kết thúc hẳn. `CostMonitoringAnswerGuide.range` giới hạn 45 s → `range_slow` "đang tổng hợp, hỏi lại sau 1–2 phút", tính tiếp ở nền (ext-244: 262–277 s → FE báo LLM_ERROR). (2) `range_summary` ghi "chưa có dữ liệu" cho tháng không có Actual (ext-243 bỏ qua 07), chú thích chỉ nhắc "tháng đang chạy" khi có, "Khung tỷ lệ cao nhất (Σ Actual / Σ Fluct các tháng đã kết thúc)". (3) Mới `range_why` (ext-250: LLM 141 s, số mâu thuẫn). (4) Bất thường vật tư theo khoảng → `item_anomaly` tháng đang xem / cuối khoảng kèm dòng giải thích (ext-251). (5) Mới `data_availability` "Tháng X có dữ liệu không?" + context tháng được hỏi ghi "Trạng thái dữ liệu=CHƯA CÓ số chi" + `AnswerPostProcessor.stripBlockLabels` (ext-254: bịa "có dữ liệu", lộ nhãn "[Dữ liệu tháng …]"). (6) Mới `item_cut_candidates` "nên cắt giảm vật tư / Category nào" (ext-104). (7) item_when: % nhận định = % dòng "Nếu giữ nhịp", SL dự phóng làm tròn (ext-218). (8) frame_status: Fluct > FC ở khung không dự báo vượt ghi "giúp khung còn trong Fluct" (ext-18 / 50 / 69). (9) "3 tháng tới / quý tới" thêm ghi chú không có dự báo các tháng sau (ext-255). (10) "Vì sao N tháng gần đây…" không còn vào multi_month. Đánh giá lại: ext-232 đúng (dòng xuất kho có dữ liệu 06–08). Eval 83 case (+6); test case thủ công: nhóm 44 (ext-260–264), cập nhật ext-50, 78, 104, 182–184, 218, 237, 239, 243, 244, 250, 251, 254, 255. Chưa làm: ngày actual = 0 (cần xác nhận), câu ghép ext-105, template cho ext-65 / 116 / 129 / 253. |
| 2026-11-17 | Hiệu năng API Cost Monitoring: `sp_CostMonitoringChart` ghi bước trung gian ra bảng tạm (#WDay, #Tgt, #Act, #Base) – trước đây CTE `Base` dùng 2 lần nên `fn_CostActualDaily` (quét `CostTool` / `CostRm`) chạy 2 lần; kết quả không đổi. `fn_CostActualDaily` + `CostTopItemsRepository` thêm khoảng thô trên cột gốc `UsedDate` (yyyyMMdd) và `Factory LIKE '612%'` để seek index (điều kiện `TRY_CONVERT` cũ giữ nguyên). Thêm `sql/05_cost_monitoring_indexes.sql` (index `UsedDate` cho `CostTool` / `CostRm`, `[Month]` cho `F2_PL_TGT`, `[Date]` cho `F2_Working_Date`). `CostMonitoringSnapshotLoader`: single-flight theo key – request đồng thời khi cache hết hạn chỉ chạy SP 1 lần. Đo lần 1 (SP ~0.96 s, 0.86 s ở `fn_CostActualDaily`: `CostCenterMaster` 41k logical reads do tra từng dòng, `CostTool` scan 3 lần do `UNION ALL`): function gom theo (ngày, tên cost center[, mã]) trước rồi mới join master; T&SL tách PR / MO / Guide bằng `CROSS APPLY (VALUES …)` trên 1 lần đọc. Log đo trong BE: `RequestTimingFilter` thêm `/api/cost-monitoring/chart`, `/detail/transactions`; `CostMonitoringSnapshotLoader` log INFO `cache=MISS|REFRESH spMs= waitMs=` khi chạy SP và `cache=WAIT` khi chờ request khác (cache HIT không log). |
| 2026-11-17 | **Actual OT**: bảng `CostOtDaily` (`sql/07_cost_ot_daily.sql`) nạp từ file "FY26 Daily Cost monitoning" (sheet PressCOGS / MoldCOGS / PG+DP-COGS / MG-COGS, cột Labor Cost – Actual – OT, K$) qua `POST /api/cost-monitoring/ot/import` (upload), `/ot/import-from-share` (+ cron tùy chọn), `GET /ot/status`; nạp xong `CostMonitoringSnapshotLoader.invalidateAll()`. `fn_CostActualDaily` thêm OT (Guide = PG + MG, số âm = 0 như Excel); `sp_CostMonitoringChart` bỏ chặn OT, cutoff OT = ngày cuối có dòng OT. Excel Cost Monitoring.xlsb có lỗi `PR_OT!P` dùng `$K$625` (PR OT tháng 11: Excel 22.6 vs file nguồn 27.2 K$) – số API đúng theo file nguồn. Trợ lý: bỏ ghi cứng "OT chưa có Actual" – kiểm tra theo dữ liệu (`actMtdLatest`, `CostMonitoringLookupAnswers.otHasActual`): get_daily_series / pre-fetch nhận OT (tối đa 9 khung) + ghi "Actual khung này mới có đến ngày X"; `data_update` / `data_availability` nêu "OT đến dd/MM"; `ot_no_data` chỉ khi tháng chưa nạp; `ot_value` nêu Actual / Fluct / dự báo; lookup (khi nào vượt, theo ngày, ngân sách còn lại…), manager (tổng quan, tổng dự báo, bộ phận chi nhiều, báo cáo…), `range_summary` tính cả OT khi có Actual; câu vật tư / dòng xuất kho / `range_why` / so cùng kỳ theo vật tư giữ T&SL, RM; `status_vs_prev` chỉ so khung có số ở cả 2 tháng. knowledge.md / rules.md cập nhật nguồn OT, trễ nạp, không đoán nguyên nhân tăng ca. `ExplainVariancePrefetchRule.plan(…, otActual)`: câu không nêu loại chi phí (ranking / overview / forecast / compare) mặc định T&SL, RM, OT khi tháng đang xem có Actual OT (snapshot cache) – pre-fetch và template `precomputed` của `CostMonitoringAnswerGuide` dùng cùng kế hoạch; `plan(question, params)` (không đọc dữ liệu) giữ T&SL, RM cho `TopItemsPrefetchRule`. |
| 2026-11-17 | Audit 17:13 "press ngày mấy có ot cao nhất ?" qua LLM (38 s) trả "30/11 – 28.4 K$" (ngày chưa tới, đọc nhầm cột Estimate; đúng: 06/11 3.18 K$). "ngày mấy / hôm mấy" thêm vào `WHICH_DAY` (lookup → `top_day`), `DAY_WHICH` (manager) và từ khóa `DailySeriesPrefetchRule`. `top_day`: khung có Actual dừng sớm hơn D (OT) ghi "mới có số đến dd/MM"; gợi ý OT không hỏi vật tư. Eval +1. |
| 2026-11-18 | Xếp hạng ngày chi theo số chưa làm tròn: chi theo ngày (`CostMonitoringLookupAnswers.dailies`) là chênh 2 số cộng dồn đã làm tròn, có thể đảo thứ hạng (audit 17:21: Press OT trả 07/11 3.2 K$, đúng là 06/11 3.18 > 07/11 3.16). `Daily` thêm `raw` (chưa làm tròn), `top_day`, ngày cao nhất của `spike_days`, cao / thấp nhất của tóm tắt tháng, "3 ngày chi lớn nhất" xếp theo `raw`; hiển thị và tổng vẫn dùng số 1 chữ số. `top_day` ghi "ngang nhau" khi ngày khác bằng ngày cao nhất sau làm tròn. |
| 2026-11-18 | So với tháng trước (audit 17:21 "so sánh ngày hôm nay vs tháng trước của press về ot": qua LLM 16 s, 15.5k token, ghi "hôm nay (16/11) vs 10/10" trong khi tool tính 01–10 cả 2 tháng). `prevMonthKind`: bỏ cụm "ngày hôm nay / tính đến nay / to date / so far" trước khi xét `PREV_MONTH_EXCLUDE` (từ "ngay" làm câu rơi về LLM) → template `prev_month`. Template và `compare_previous_month` ghi "Kỳ so sánh = 01–dd/MM vs 01–dd/MM" thay cho "Đến ngày (D)" (khung có Actual dừng sớm hơn D, vd OT, ghi "mới có số đến dd/MM"); thiếu Actual ghi "chưa có số". `knowledge.md` cập nhật mô tả tool. |
| 2026-11-18 | Ngân sách prompt cho kết quả tool (audit 17/11: 75/319 lần gọi LLM vượt 16 384 token). WARN `prompt too large` đã có (`prompt-token-warn` = 13000). `ChatOrchestrator`: kết quả tool của mỗi vòng cắt theo token còn lại đến `prompt-token-warn` (tối thiểu 800 ký tự / tool), log WARN `tool results cut to prompt budget` (rid, screenKey, round, số kết quả bị cắt); `truncateToolResult` cắt ở cuối dòng gần nhất (không để dòng `Nhãn=giá trị` dở). Pre-fetch và system prompt chưa đổi – vẫn cần rút gọn `rules.md` / `knowledge.md`. |
| 2026-11-18 | Tài liệu: thêm mục "Import OT từ share khi chạy Docker" (mục 6). Docker Desktop không đọc được UNC `//192.168.0.6/...`, mount CIFS bị `permission denied` → robocopy về `D:\Viet\Backlog\cost-ot` (Task Scheduler `CostOT-Copy` 16:00 thứ Tư), bind-mount `/data/cost-ot`, `COST_MONITORING_OT_SHARE_PATH` / `COST_MONITORING_OT_SHARE_CRON=0 10 16 * * WED` trong `build image_API.bat`. Không đổi code. |
| 2026-11-18 | Lỗi "Ở tháng trước PRESS mua tool nào nhiều nhất" trả template xếp hạng khung theo Actual / Fluct (tháng 2026-10). Nguyên nhân: `ISSUE_MOST` chỉ khớp cụm liền "mua nhiều nhất" → `item_most_issued` không nhận; câu rơi xuống `previousMonthOverview` → RANKING (DETAIL của classifier thiếu "tool"). Sửa: `CostMonitoringItemAnswers.ISSUE_MOST_SPLIT` (mua / xuất / dùng / lấy … ≤ 4 từ … nhiều nhất; "dụng cụ" không tính là "dùng") + "buy / use the most"; thêm tool / dụng cụ / dao cụ / vật liệu / phụ tùng vào DETAIL (`CostMonitoringIntentClassifier`, `CostMonitoringAnswerGuide`); `previousMonthOverview` bỏ qua câu có nêu vật tư / tool. |
| 2026-11-18 | Đối chiếu file `docs/FY26 Daily Cost monitoning_FY26.xlsx` (nguồn OT): OT 10/2026 khớp màn hình (PRESS 82.6, MOLD 29.0, GUIDE = PG+DP 28.65 + MG 6.99 = 35.6 K$), ngày OT cao nhất PRESS 11/2026 = 06/11 3.18 K$ khớp. File không có FC (cột FC trống) nên không đối chiếu được FC / Fluct; cột Tool của PressCOGS (194.6 K$ tháng 10) khác PRESS T&SL trên màn hình (191.4 K$) – phạm vi cost center / thời điểm chốt khác nhau (cần xác nhận), màn hình không dùng cột này. `knowledge.md` thêm mục 2a (sheet → bộ phận, PG = PRESS GUIDE gồm Dowel Pin, MG = MOLD GUIDE, Labor = Basic + OT, RM ≠ R&M, các chi phí không có trên màn hình); `rules.md` thêm quy tắc chi phí không có trên màn hình. Template `not_on_screen` (`CostMonitoringAnswerGuide.notOnScreen`): câu hỏi R&M / sửa chữa / bảo trì, lương cơ bản / Basic / Labor Cost / nhân công, Packing / Outside Cost / MTO / MTS mà không nêu OT / T&SL / RM → trả lời bằng code, không để template tra cứu đưa số khung khác. Eval +7 (tool tháng trước, OT tháng 10 ba bộ phận, R&M, Basic) và siết case "ngày mấy có OT cao nhất" (06/11, 3.18). |
| 2026-11-18 | Eval 89/92. (1) "press ngày mấy có ot cao nhất" qua LLM trả sai 07/11 3.2 K$ (đúng 06/11 3.18 K$): "ngày mấy" bỏ dấu = "ngay may", `NOT_ITEM` hiểu "may" là máy → không vào `top_day`. `CostMonitoringLookupAnswers.kind`: bỏ "ngày / hôm mấy" trước khi xét ITEM / NOT_ITEM. (2) `range_why` báo nhầm lộ nhãn "KẾT LUẬN" do ghi chú "không kết luận nguyên nhân sản xuất" → đổi thành "chưa xác định được nguyên nhân từ sản xuất". (3) "Tháng 3 năm nay có dữ liệu không?": tháng 2026-03 nay đã có số (T&SL / RM / OT đến 31/03) → cập nhật kỳ vọng eval. |
| 2026-11-18 | Eval lần 2: 91/92. `top_day` vào template nhưng tự mâu thuẫn: "06/11 3.1 K$ … Tiếp theo: 07/11 3.2 K$" – xếp theo số chưa làm tròn (06/11 3.18 > 07/11 3.16) nhưng hiển thị hiệu 2 MTD đã làm tròn. `topDay`: hiển thị chi của chính ngày làm tròn 1 chữ số (06/11 3.2, ngang nhau với 07/11 3.2, ghi "ngày trên cao hơn một chút theo số chưa làm tròn"). `get_daily_series` / tổng cộng dồn giữ cách cũ (hiệu MTD làm tròn). Dòng "Tiếp theo" bỏ các ngày đã ghi "ngang nhau". Eval lần 3: 92/92. |
| 2026-11-18 | Hỏi số của 1 tháng khác ("OT PRESS tháng 10 bao nhiêu?", "PRESS T&SL tháng trước chi bao nhiêu?") trước qua LLM 7–34 s. `CostMonitoringAnswerGuide.otherMonthValue` (trong `otherMonth`, sau chi tiết vật tư): bỏ cụm tháng khỏi câu, phân loại như câu tháng đang xem với snapshot tháng được hỏi, chỉ nhận `ot_value` / `frame_value` (tháng đã kết thúc: không có dự báo). Tháng tương lai / trùng tháng đang xem → luồng cũ. Eval: 3 câu OT tháng 10 yêu cầu `llmCallCount=0`, thêm 1 câu `frame_value` tháng trước (93 case). Eval lần 4: 92/93 – "tháng trước" (không kèm số) không phải "tháng khác" của `QuestionMonthDetector` nên đi `guideCurrent` → gọi thêm `otherMonthValue` ở đó (sau chi tiết vật tư); câu so sánh ("so với", "cùng kỳ", "tháng này"…) không dùng template này. |
| 2026-11-18 | Bộ test UI 259 câu (ai-test-suite 15:47). Sửa: (1) `when_exceed_pl` mới – "Khi nào X vượt PL?" trước qua LLM gán ngày vượt Fluct cho PL; dùng chung `whenExceedFc` với mốc PL TGT. (2) `bp_compare` mới – "So với BP thì sao?" trước LLM 46 s trả "không có dữ liệu BP" dù chart có cột `bp`; so BP với Actual và dự báo cuối tháng, không có BP thì nói rõ (không thay bằng FC); `frame_value` ghi thêm BP. (3) `item_compare` mới – "So sánh vật tư X với Y": top 5 vật tư mỗi khung + mã chung (trước LLM 43 s gán nhầm mã EDM WIRE). (4) Câu cụt "Fluct PRESS T&SL hả?" → `frame_value` (trước LLM 29 s). (5) `otherMonthValue` nhận thêm `day_spend` / `top_day` / `spike_days` ("Ngày 3 tháng 10 PRESS T&SL chi bao nhiêu?" trước LLM 15 s). (6) `statusVsPrev`: không kết luận "đỡ hơn" khi ít khung vượt hơn nhưng tổng phần vượt lớn hơn (8/9 +188.4 so với 9/9 +178.9). (7) Ghi chú OT: câu chỉ hỏi RM / T&SL mà OT đã có Actual → "Chỉ tính … theo câu hỏi (không gồm OT)" thay vì "OT chưa có Actual". (8) Ngày dự kiến vượt đã qua (OT Actual trễ, vd vượt từ 17/11 khi hôm nay 18/11) → thêm "theo Estimate, Actual mới đến dd/mm nên chưa xác nhận" (`CmText.staleCrossNote`). (9) "3 ngày chi lớn nhất" / `top_day`: xếp theo số hiển thị trước, số gốc sau (trước "0.9; 0.8; 0.9"). (10) "Vì sao X tệ hơn Y": viết hoa đầu câu, thêm dòng **Yếu tố** (chi so với tiến độ theo % Fluct, Fluct so với FC). (11) `division_spend` thêm % Fluct dự báo. Eval thêm 8 case. Chưa xử lý: tháng tương lai ("Tháng 12 dự kiến chi bao nhiêu?") vẫn LLM vì `ChatOrchestrator` coi là mismatch (cần mở rộng hợp đồng core); truy vấn lạnh chậm (ext-232 106 s, ext-221 30 s, ext-241 27 s). |
| 2026-11-18 | "Ngày hôm qua, PRESS mua tool nào nhiều nhất?" trả cả tháng (01/11–17/11). `CostMonitoringItemAnswers`: `item_most_issued` có mốc 1 ngày (hôm qua, hôm kia, ngày N, thứ X – dùng `CostMonitoringLookupAnswers.singleDay` / `resolveDay`) → chỉ tính dòng xuất đúng ngày đó, tiêu đề "xuất nhiều lần nhất (ngày dd/mm (Thứ …))"; ngày chưa có dòng xuất (RM chậm 1 ngày, ngày nghỉ) → nói rõ; ngày ngoài tháng đang xem → LLM. Eval thêm 1 case (102). |
| 2026-11-18 | "So sánh 17 tháng này vs 17 tháng trước của PRESS T&SL" (ý: ngày 17) bị `multi_month` hiểu là "17 tháng gần đây" rồi cắt còn 6 tháng. `CostMonitoringManagerAnswers.monthsBack`: "N tháng này", "ngày N tháng này / trước" là mốc ngày → không phải số tháng; N > 12 cũng không nhận (giống giới hạn khoảng của core). `CostMonitoringLookupAnswers.prev_month`: bỏ cụm "N tháng này / trước" trước khi xét từ loại trừ "ngày"; chỉ dùng template khi N trùng ngày có actual của khung (prev_month so cùng kỳ 01–ngày actual), khác → LLM. Eval thêm 1 case (103; không ép `llmCallCount` vì phụ thuộc ngày actual khi chạy). |
| 2026-11-18 | (1) "So sánh ngày 17 tháng này vs ngày 17 tháng trước": `prev_month` nhận mốc ngày N ≤ ngày actual của khung (trước chỉ khi N = ngày actual) và thêm dòng đầu "**Chi riêng ngày N**" của 2 tháng (hiệu Act MTD) trước khối lũy kế cùng kỳ (`withDayCompare`). (2) "PRESS T&SL mua những gì nhiều nhất và ngày nào là dùng tiền nhiều nhất?" chỉ trả lịch xuất 1 vật tư (`item_when`). `CostMonitoringAnswerGuide.itemAndTopDay`: tách tại "và ngày / hôm nào" (phần sau có "dùng / chi tiền…"), phần 1 -> `item_most_issued`, phần 2 -> `top_day` (mượn khung của phần 1), ghép 1 câu trả lời. `CostMonitoringItemAnswers`: "mua những gì / cái gì" được hiểu là hỏi vật tư. Eval thêm 2 case (105). |
| 2026-11-19 | Bảng giao dịch drawer: tìm / lọc dropdown / sắp xếp chuyển sang server-side (FE trước phải tải đủ ~51 trang × 200 dòng rồi xử lý ở trình duyệt). `/detail/transactions` thêm `q`, `sort`, `date` / `category` / `costCenter` / `machine` (lặp lại được, `""` = ô trống) → `CostTransactionFilter`; có bộ lọc thì 1 truy vấn `findFilteredPage` (trang + `COUNT/SUM OVER ()`), không thì giữ đường cũ (cache `countRows` / `findTotal`). Thêm `/detail/transactions/facets` (giá trị + số dòng cho dropdown, bỏ bộ lọc của chính cột). Export nhận cùng bộ lọc / thứ tự. `/detail` không đổi. Tìm không dấu dùng `COLLATE Latin1_General_CI_AI` trên chuỗi ghép (cần xác nhận không lỗi xung đột collation trên DB thật). |
| 2026-11-23 | Xác thực / phân quyền chung `F2_ProductionControl_*` (toàn BE, không chỉ trợ lý): login trả `token` (32 byte, DB chỉ lưu SHA-256 trong `F2_ProductionControl_Session`, hết hạn trượt 12h, tối đa 7 ngày) + `expiresAt`; `roles` lấy từ `vw_F2_ProductionControl_EmpPerm` (bỏ `determineRoles` / `findAccountRoles`). Thêm `/auth/logout`, `/auth/me`; login sai 5 lần / 5 phút / (MSNV + IP) → 429; `auth.register.enabled` (mặc định false). `ProductionControlAuthFilter` (Bearer → `CurrentUser`) + `@RequirePerm` (`RequirePermInterceptor`, cache quyền 60s). `auth.enforce` (mặc định false: chỉ log WARN "would-deny", tạm nhận `X-Employee-Id`). Trợ lý: `/api/assistant/*` chỉ cần đăng nhập, `userId` audit log + khóa rate limit lấy từ phiên; `/api/admin/assistant-logs` = `ASSISTANT_LOG` V (export X), bỏ `AssistantLogAdminGuard`. Cost Monitoring: bỏ `cost-monitoring.ot.import-roles`, import = `COST_MONITORING` X. CORS global `app.cors.allowed-origins` (bỏ `@CrossOrigin("*")`). |
| 2026-12-09 | Mốc Actual RM: trước cố định hôm kia (09/12 chỉ hiện đến 07/12 dù đã có số 08/12). `sp_CostMonitoringChart`: bỏ `@AsOfRM`, `#OtCut` → `#DataCut` (OT theo từng Div như cũ; RM = ngày cuối có dòng RM ≤ hôm qua, chung 3 Div). Java: `CostMonitoringSnapshotLoader.actualCutoff(cost)` (RM = ngày cuối có Act RM của tháng hiện tại, lỗi / chưa có → hôm qua) thay `today − 2` ở `TopItemsTool`, `CostMonitoringItemAnswers.period` / `spanPeriod`, `CostMonitoringLookupAnswers.itemsTo`, `CostMonitoringRangeAnswers.to`. `knowledge.md` / `rules.md` bỏ "RM đến hôm kia". Cần chạy lại `sql/04_sp_cost_monitoring_chart.sql` trên DB. |
| 2026-12-16 | Thêm Claude API cho câu hỏi cần LLM (`core/llm/claude/`, SDK `anthropic-java` 3.22.0), **mặc định tắt**. Chỉ màn hình trong `assistant.claude.screen-keys` và người dùng có token. Mỗi lần gọi có START / END vào `claude.audit_log`, token + chi phí vào `F2_ProductionControl_AssistantLlmUsage` (`sql/08_assistant_llm_usage.sql`), chặn theo ngân sách ngày; mọi lỗi về LM Studio. `ChatOrchestrator` chọn LLM theo `Route` (client, mạch ngắt, ngưỡng prompt riêng). Audit JSONL: `llmCalls[].model`. |
| 2026-12-16 | Cost Monitoring – sửa sau khi chấm câu trả lời của Claude: (1) `explain_variance` đổi nhãn "Tỷ trọng 3 vật tư trong ngày" → "… trong chi phí trực tiếp của ngày" (trước bị hiểu là % tổng chi ngày gồm phân bổ). (2) Cảnh báo "Gần hết FC+Inven" (`nearlyUsedUp`, ≥ 90%, chưa vượt, chi nhanh hơn tiến độ) trong context, khối KẾT LUẬN, câu mở đầu và các template (tổng quan, dự báo, xếp hạng, đã vượt, bất thường hôm nay, tóm tắt, điểm cần chú ý, khung đỏ). (3) "So sánh vật tư X với Y": template `item_compare` trước bị từ "so sánh" (`EXCLUDED`) chặn nên luôn qua LLM; nay chạy đúng; câu so sánh Category / máy qua LLM có chỉ thị riêng. (4) "So với tháng trước, nguyên nhân": khối KẾT LUẬN riêng `samePeriodConclusion`. (5) % đã dùng hiển thị tính từ số đã làm tròn (`usedPct`), gồm cả KPI `/detail` và `get_daily_series`. Sửa `knowledge.md` mục 5: thiếu PL thì Estimate / dự báo theo FC. Đã biên dịch, chưa chạy eval. |
| 2026-12-16 | Cost Monitoring: "mua gì nhiều nhất" (không có chữ "vật tư") bị trả xếp hạng khung. `CostMonitoringItemAnswers.asksWhatThing` nhận "mua / xuất / dùng / chi / tốn / tiêu / xài … gì (món nào, cái nào) … nhất": mua / xuất / dùng nhiều nhất → `item_most_issued`; chi / tốn / mắc nhất → `top_item`; các câu này không còn là intent `ranking`. Thêm 3 case eval (chưa chạy). |
| 2026-12-16 | `item_most_issued`: câu có "mua … nhiều nhất" xếp theo **thành tiền** (người dùng xác nhận; `byAmount`, audit `sort=amount`), kèm mã xuất nhiều lần nhất để so. "nhiều lần / thường xuyên / số lượng", "xuất / dùng nhiều nhất" và tool `get_item_insight` vẫn theo số lần. `CmText.itemLabel`: "*" trong tên vật tư → "×" (FE đọc markdown làm mất dấu: "455*150*228.60MM" hiện "455150228.60MM"). Sửa 3 case eval (chưa chạy). |
| 2026-12-16 | Cost Monitoring: "Vì sao X ngày 14/12 chi cao?" trước trả nguyên nhân dự báo vượt của cả tháng (`why_frame`); nay là template `why_day`: chi ngày đó, thứ hạng, so trung bình các ngày có chi khác, 5 vật tư tốn tiền nhất + tỷ trọng trong chi phí trực tiếp của ngày. `item_compare` thêm câu chốt ở đầu (vật tư tốn tiền nhất từng khung). Thêm 1, sửa 1 case eval (chưa chạy). |
| 2026-12-16 | Cost Monitoring: template `day_compare` cho câu so 2 ngày của 1 khung ("Vì sao X ngày 14/12 chi cao hơn ngày 1/12?", "So sánh … ngày 14/12 với ngày 1/12"). Trước đó qua Claude nhưng không giải thích được vì `explain_variance` chỉ có vật tư của ngày chi cao nhất. Thêm 1 case eval (chưa chạy). |
| 2026-12-16 | Cost Monitoring: (1) tiến độ của trợ lý tính theo **ngày làm việc** (`WD_Office`) như màn hình chi tiết (PRESS T&SL đến 15/12: 161.7 × 13/27 = 77.9, trước 78.2 theo ngày lịch) – áp dụng cho tiến độ, chi vượt tiến độ, kịch bản "chi đúng target", dự báo dự phòng theo Fluct, `get_daily_series`, điểm chênh của gợi ý "cần theo dõi", đường nhịp / ngày của chart chi từng ngày. `CostMonitoringSnapshotLoader` đọc thêm lịch khi nạp snapshot. (2) `why_day` tách tổng ngày = chi phí trực tiếp + phân bổ, điều chỉnh. (3) Ngưỡng "gần hết FC+Inven" 90% đã xác nhận. Chưa chạy eval. |
| 2026-12-16 | "Theo tiến độ nên chi" (`CostMonitoringAssessment.paceTarget`) tính từ Fluct / FC đã làm tròn 1 chữ số: trước đó dùng số gốc nên ghi "161.7 × 13/27 = 77.8", lệch 0.1 so với màn hình (77.9). Kịch bản "từ nay chi đúng target" tính theo cùng số này. |
| 2026-12-16 | Cost Monitoring – sau khi chấm 5 câu qua Claude: (1) câu "so với tháng trước, nguyên nhân": khối KẾT LUẬN kèm top 3 Category / vật tư tăng và giảm (`ExplainVarianceTool.samePeriodChanges`); trước đó chỉ lấy từ `explain_variance`, bị cắt ở 3000 ký tự nên mất phần "giảm mạnh nhất". (2) "… có nên lo không" (1 bộ phận, câu dự báo): mở đầu bằng mức rủi ro tính sẵn (`worryInstruction`), không đẩy lại "do người quản lý quyết định". (3) Dự báo ghi "phân bổ PL Simu theo lịch nhà máy" (`WD_All`) thay "ngày làm việc còn lại", tránh lẫn với lịch văn phòng của tiến độ. Chưa chạy eval. |
| 2026-12-17 | Trả lời tiếng Nhật (`lang = ja` hoặc câu hỏi có chữ Nhật): `JapaneseQuestionNormalizer` + `glossary-ja.json` của màn hình đổi câu hỏi thành từ khóa để nhận diện; template đưa cho LLM dịch (`PromptBuilder.precomputedAnswer`), số vẫn do code tính; `PromptGuard` có mẫu chặn và câu từ chối tiếng Nhật. Câu tiếng Anh ngắn ("PRESS T&SL forecast?") được nhận là tiếng Anh (`ENGLISH_STRONG`). Chưa chạy eval |
| 2026-12-17 | Cost Monitoring – 3 câu khác nhau ("TGT trên ngày là bao nhiêu", "how much is daily target", "difference of act month-end by PL and at current pace") đều ra thẻ "dự báo vượt", câu trả lời thật bị FE gập dưới thẻ. Thẻ nay chỉ kèm template `why_frame`, `frame_status`, `forecast_one` (`CostMonitoringChartBuilder.CARD`), không kèm câu LLM trả lời; thêm template `daily_target`, `forecast_bases`; câu có "khác nhau / chênh lệch / difference" không dùng template dự báo; "at current pace" không còn bị hiểu là hỏi xu hướng |
| 2026-12-17 | Cost Monitoring – sau khi chấm 5 câu: (1) "T&S" (gõ thiếu) nhận là T&SL; (2) "MOLD T&SL over 100% why" (1 khung) trả nguyên nhân (`why_frame`, câu đầu có thêm % FC+Inven dự báo) thay vì `badge_explain`; hỏi cách hiển thị ("vì sao ghi OK 44%") vẫn là `badge_explain`; (3) bỏ chữ "Actual" lặp trong `badge_explain` bản tiếng Anh; (4) `forecast_bases` không ghi phép tính từ số đã làm tròn (lệch 0.1 so với kết quả) |
| 2026-12-17 | Cost Monitoring: mọi số **mỗi ngày** đổi từ ngày lịch sang **ngày làm việc** (`WD_Office`), theo yêu cầu người dùng, cả trợ lý và API màn hình: tốc độ chi (`currentRate`), dự báo theo tốc độ hiện tại (`projected*`), ngân sách còn lại / ngày, nhịp target / ngày. Vd PRESS T&SL đến 16/12: 103.1 / 14 = 7.36 K$/ngày (trước 6.44), cuối tháng 198.8 (trước 199.7), tối đa 58.7 / 13 = 4.52 (trước 3.91), target 5.99 (trước 5.22). Dự báo chính theo PL và trạng thái vượt / không vượt không đổi |
| 2026-12-17 | Cost Monitoring – đối chiếu với Excel "KVH Cost Monitoring.xlsb" (đến 16/12): Actual T&SL lệch do Excel đổi tỷ lệ phân bổ chi phí chung. `fn_CostActualDaily` (`sql/02_fn_cost_actual_daily.sql`) dùng tỷ lệ theo ngày hiệu lực: tỷ lệ mới từ 01/12/2026 (cần xác nhận), các tháng trước giữ nguyên. PRESS / MOLD / GUIDE T&SL 103.1 / 46.1 / 40.1 → 101.3 / 47.3 / 40.6 (tính từ file Excel; **cần chạy lại file SQL**). Không đổi Java. |
| 2026-12-17 | Cost Monitoring – `knowledge.md`: sửa câu "Ratio do hệ thống tự cập nhật mỗi ngày" (Ratio do macro của file Excel ghi vào `F2_Working_Date`). Quyết định của người dùng: **không đưa doanh số / tồn kho chi tiết vào trợ lý** (chỉ dùng Ratio). |
| 2026-12-22 | Claude API – sửa theo audit 24 câu (16–17/12): (1) cache prompt giữ 1 giờ (`assistant.claude.cache-ttl`): phần cố định ~30k token, với 5 phút phải ghi lại 9/24 câu, với 1 giờ 3/24; chi phí phần cố định ước tính giảm ~40% (mẫu nhỏ, cần theo dõi thêm); `CostUsd` tính riêng giá ghi 1 giờ. (2) Giới hạn riêng cho Claude: `tool-result-max-chars` 8000 (trước dùng 3000 ký tự của LM Studio), `chars-per-token` 1.5, `prompt-token-warn` 60000 (trước 40000, gần bằng prompt gốc nên kết quả tool có thể bị cắt còn 800 ký tự). Về LM Studio thì dựng lại prompt với pre-fetch cắt như cũ. (3) Claude có suất đồng thời riêng, chỉ lấy suất LM Studio khi chạy lại bằng LM Studio. (4) Kết quả tool lỗi gửi kèm `is_error`. Eval 80/116: 36 câu trượt đều thuộc case viết khi tháng 2026-11 đang diễn ra |
| 2026-12-22 | Eval theo tháng hiện tại: `month: "current"` và biến `{{month}}` / `{{prevMonth}}` / `{{mm}}` / `{{lastDay}}` (`EvalMonthResolver`). Cost Monitoring: 54 case chuyển sang `current` (36 case trượt vì tháng 11 đã kết thúc + 18 case hỏi "tháng này"), thêm 6 case tháng đã kết thúc (2026-11) → 122 case. Sửa kỳ vọng đã cũ so với template ("Dữ liệu mới nhất", "thời gian", "mốc FC+Inven" của `when_exceed_pl`), bỏ kỳ vọng phụ thuộc số liệu tháng 11; câu `why_premise` đổi GUIDE RM → PRESS T&SL. Eval 122/122 (116 template / 6 Claude, 215 s) |
| 2026-12-22 | Cost Monitoring – thống nhất cách đếm khung dự báo vượt: luôn gồm cả khung đã vượt thực tế ("8/9 khung dự báo vượt FC+Inven, trong đó 1 khung đã vượt thực tế (PRESS OT)"), trước đây có câu ghi "7 khung dự báo vượt, 1 khung đã vượt", có câu ghi 8/9. Áp dụng cho tổng quan / dự báo chung, bất thường hôm nay, khi nào vượt, báo cáo / điểm cần chú ý, so với tháng trước, lời chào, context gửi LLM (dòng "Tổng số khung dự báo vượt FC+Inven"). Câu "cứ chi như vậy" không liệt kê khung đã vượt 2 lần. Không đổi `status` của API. Eval 17:26: 122/122 (116 template / 6 Claude, 173 s). Sau eval: `multi_month` tính cả OT (trước ghi tháng 9 "3/6 khung", câu hỏi riêng tháng 9 ghi 6 khung), thêm kỳ vọng "6/9", "9/9" (eval 17:42 đạt) |
| 2026-12-22 | Cost Monitoring: (1) "Hôm qua có gì bất thường?" mở đầu bằng "Hôm qua (dd/MM) …", chưa có số hôm qua thì nói rõ (trước ghi "Hôm nay"). (2) Câu vật tư nhiều bộ phận chậm 6–39 s: mỗi loại chi phí 1 truy vấn thay cho 3 (PRESS / MOLD / GUIDE đọc lại cùng khoảng dữ liệu), dòng xuất lớn chạy song song và có cache; ghi log truy vấn ≥ 2 s. Eval 17:42: 122/122, 72 s (trước 173 s), nội dung các câu vật tư không đổi. Lần nhanh nhất của code cũ → nay: tổng quan + vật tư bất thường 12.0 → 4.8 s, "Từ đầu năm vật tư nào bất thường" 10.0 → 4.9 s, "3 tháng trước vật tư nào xuất nhiều nhất" 5.8 → 6.0 s (lúc DB chậm code cũ mất 21–40 s; chưa đo code mới lúc DB chậm) |
| 2026-12-22 | Eval thêm nhóm câu hỏi mở: `EvalCase.group` / `checklist`, tham số `group` của `/api/assistant/eval` (mặc định vẫn chỉ chạy 122 câu hồi quy), `EvalResult` thêm `group`, `model`, `effort`, `toolCalls`, `checklist`. Cost Monitoring: 20 câu mở (nguyên nhân so cùng kỳ, phân tích khung, đề xuất / ưu tiên, câu có tiền đề sai hoặc không có dữ liệu, 1 câu tiếng Anh). Eval 17:55: 19/20 đạt, 173 s, 27 lần gọi Claude; chấm tay theo checklist: 10 tốt, 6 dùng được, 4 chưa đạt |
| 2026-12-22 | Cost Monitoring – sửa sau eval câu hỏi mở: (1) Cho phép trợ lý đề xuất / chọn ưu tiên khi được hỏi thẳng (`rules.md` mục "Đề xuất và chọn ưu tiên"), không đẩy lại cho người quản lý; vẫn không khuyên chi thêm, không kết luận "chấp nhận được". (2) Thêm số tính sẵn "Mức cần giảm để không vượt FC+Inven" (K$ và % phần dự kiến còn chi; đã vượt thực tế → không còn kéo về được) vào context và explain_variance. (3) So cùng kỳ: người dùng hỏi có phải do khoản không thuộc loại chi phí đó (vd lương với T&SL) → trả lời "Không". (4) "Có lãng phí không": tự tra vật tư bất thường, nêu dữ liệu còn thiếu. (5) get_daily_series thêm dòng "Hiện trạng": % đã dùng theo FC+Inven mới nhất (trước lệch với màn hình khi Ratio đổi sau ngày có actual cuối, vd MOLD OT 77.5% và 73.8%). (6) Vật tư bất thường: ghi rõ số K$ là phần tăng so với bình thường, không phải tổng tiền. (7) Category trùng tên chỉ số (RM có Category "FC") hiển thị "Category FC". Eval 2026-12-23 07:03: câu mở 19/20 (trượt 1 câu vì không nêu tên khung), hồi quy 120/122 (2 câu "hôm qua" trượt vì ngày 22/12 chưa có dòng xuất kho T&SL) |
| 2026-12-23 | Cost Monitoring: (1) Cảnh báo khi số hôm qua của T&SL / RM có thể chưa đủ (`CostMonitoringDataGap`, mục 5) – eval sáng 23/12: 22/12 chưa có dòng T&SL, số khung dự báo vượt từ 8/9 còn 6/9 mà không có ghi chú nào. (2) 3 dạng câu mở bị template bắt nhầm nay qua LLM (`openKind`); thêm 3 câu vào eval nhóm `open` (23 câu). (3) `rules.md`: câu về 1 khung luôn nêu tên khung ở câu đầu; cách trả lời "nếu ngừng vật tư X" và "có chung nguyên nhân không". Chưa chạy eval lại |
| 2026-12-23 | `/api/assistant/chat`: thêm `engine` (request, `auto` / `local`) và `answeredBy` (response: engine, model, fallback) để tab Bộ test của FE lọc câu theo nguồn trả lời và chạy riêng bằng LM Studio. Người dùng thường không gửi `engine` nên hành vi không đổi |
| 2026-12-23 | Bộ test UI (repo web, không đổi code BE): thêm 36 câu mở (23 câu của eval nhóm `open` + 13 câu mới: nối tiếp, tiền đề sai, thiếu dữ liệu, tiếng Anh, tiếng Nhật); kỳ vọng cũ chuyển sang tên FC+Inven, biến tháng `{{month}}` / `{{m-1}}` và hành vi hiện tại; gộp 25 câu trùng. Câu nối tiếp gửi kèm `history`. Lưu ý: `history` chỉ vào prompt của LLM; template và nhận diện khung chỉ xét câu cuối, nên "Còn GUIDE thì sao?" sau câu về PRESS T&SL có thể trả tình hình GUIDE thay vì tiếp ý cũ (cần xem kết quả chạy) |
| 2026-12-23 | Cost Monitoring – sửa sau khi chấm 36 câu mở (21 đạt / 8 một phần / 7 trượt; 7 câu trượt gồm 5 câu template và 2 câu LM Studio): (1) thêm 4 loại câu mở luôn qua LLM (`open_no_spend`, `open_claim_cause`, `open_reasonable`, `open_trust`) và câu nối tiếp (`CostMonitoringFollowUp`; hợp đồng mới `ScreenModule.answerGuide(question, previousQuestions, …)`). (2) Ratio nằm trong snapshot, đọc cùng lúc với FC+Inven: trước đó Ratio đọc thẳng DB còn FC+Inven lấy từ cache 3 phút nên câu trả lời có 2 số lệch nhau. (3) Nguyên nhân phần vượt (target bị hạ / vượt FC) tính sẵn cho từng khung (`CmText.overCause`), dùng chung cho context, `explain_variance`, khối KẾT LUẬN. (4) Claude kết thúc bình thường mà không viết gì → hỏi lại 1 lần rồi mới về LM Studio. (5) Bỏ chữ "Fluct" còn sót trong câu trả lời giá trị khung. `rules.md` thêm mục "Câu có tiền đề, câu nối tiếp"; eval nhóm `open` thêm 5 câu (28 câu). Chưa build, chưa chạy lại bộ test |
| 2026-12-23 | Cost Monitoring – sửa sau khi chấm lại 36 câu mở (31 đạt / 5 một phần / 0 trượt): (1) Ratio âm chỉ nói "target bị hạ theo Ratio", không nói sản lượng / doanh số / tồn kho giảm (người dùng xác nhận): sửa `rules.md`, `knowledge.md`, nhãn trong `CmText`, `ExplainVarianceTool`, thẻ "vì sao". (2) Bỏ "Tỷ lệ giải thích" của `explain_variance` (mức tăng so với tháng trước chia cho phần chi vượt tiến độ – 2 mốc khác nhau). (3) "Chênh so với PL" chỉ xuất khi tháng đã kết thúc hoặc Actual đã vượt PL. (4) `get_item_insight`: nhãn % ghi rõ "chi phí trực tiếp"; thêm `mode=recurring` (khoản một lần / lặp lại hằng tháng). (5) Câu "vì sao A và B chi khác nhau" có hỏi vật tư: khối KẾT LUẬN yêu cầu trả lời mức chi trước, rồi vật tư. (6) `rules.md`: cấm chữ "tính sẵn" trong câu trả lời, số nhóm phải khớp số mục, ngưỡng "phân tán" 50% → 30%, chọn khung phải nói khó hay dễ theo % cần giảm (mốc 20% / 40% tự đặt, cần xác nhận), giải trình đủ 3 phần, hỏi doanh số không đưa số thay thế. (7) Ghi mức ngân sách đang đặt 15 USD/ngày. Eval nhóm `open`: thêm "tính sẵn" vào `mustNotContain`, cập nhật checklist. Chưa build, chưa chạy lại bộ test |
| 2026-12-23 | Cost Monitoring – sửa sau khi chấm lượt 09:52 (chạy lại 10 câu mở: 8 đạt / 2 một phần): (1) Khung nên tập trung chọn bằng code (`CostMonitoringPriority`, dòng "Khung nên tập trung" trong context): mức vượt K$ lớn nhất trong các khung chưa vượt thực tế và cần giảm ≤ 50% phần dự kiến còn chi (người dùng đồng ý) – trước đó tiếng Việt và tiếng Anh chọn 2 khung khác nhau. (2) Mức khó / dễ kéo về tính sẵn (`CmText.recoverLevel`, mốc 20 / 40 / 60%, cần xác nhận), thêm mức "rất khó, gần như không kịp". (3) Khoản xuất lớn (`findUnusualLines` / `warmUnusualLines`: `explain_variance`, `item_anomaly`, câu theo ngày) đã trừ hàng trả kho, nên không còn lệch với top vật tư. (4) `rules.md`: không để lộ chỗ tự sửa, "còn dư" không kèm dấu trừ, câu "do máy hỏng" nói thiếu dữ liệu ngay câu đầu. Chưa build, chưa chạy lại |
| 2026-12-23 | Sửa sau khi chấm lượt 10:17 (36 câu mở: 32 đạt / 4 một phần / 0 trượt): (1) `get_daily_series` và `explain_variance` dùng chung `dailies()` trên số gốc, thêm dòng ngày chi lớn nhất / thấp nhất xếp sẵn (trước lệch tới 0.1 K$ ở khung nhỏ). (2) `compare_previous_month` thêm mức vượt FC+Inven 2 tháng và kết luận tháng nào vượt nhiều hơn. (3) `get_top_items` thêm cost center của từng vật tư và top 3 vật tư của cost center đứng đầu; `rules.md` cấm ghép khi dữ liệu không ghi. (4) Câu nối tiếp "tóm lại 1 câu": tối đa 2 con số; glossary tiếng Nhật thêm "分析" để câu phân tích được pre-fetch `explain_variance`. (5) `rules.md`: không viết "thấp hơn -x", chỉ gọi "mới phát sinh" với món có nhãn "(mới, cùng kỳ không có)", phần giống / khác không sót khung. (6) Core: `AnswerPostProcessor.separateJapaneseBold` chèn dấu cách cạnh `**` trong câu tiếng Nhật để Markdown nhận chữ đậm |
| 2026-12-23 | Thêm `POST /api/assistant/translate` (`core/chat/AnswerTranslator`): dịch câu trả lời sang vi / en / ja cho nút "Dịch" trong khung chat, chọn LLM như `/chat`. |
| 2026-12-23 | Sửa sau khi chấm lượt 11:01 (12 câu chạy lại, đều đạt; 24 câu còn lại chưa chạy trên bản mới): (1) câu "tóm lại 1 câu" và `rules.md`: tách mức dự báo vượt (cuối tháng) khỏi ngày bắt đầu vượt, cấm "vượt +x K$ từ ngày …". (2) Các việc đề xuất không được trùng vật tư. (3) Tiếng Nhật: dự báo dùng "見込み", không dùng "予定". (4) Quy tắc dấu trừ có thêm ví dụ tiếng Anh ("59.3 K$ below FC"). Chưa chạy lại |
| 2026-12-24 | Cost Monitoring – bảng giao dịch / export T&SL thêm dòng chi phí chung (F2 / HT2 / HT-G) × tỷ lệ của bộ phận (`share`), tổng bảng = Actual (`CostTopItemsRepository.TSL_SHARED_BASE`). Trợ lý không đổi: top vật tư, nguyên nhân vẫn chỉ tính cost center trực tiếp. Bảng mở nhanh hơn: cache trang đầu, index `CostTool` / `CostRm` thêm cột bảng cần (`sql/05_cost_monitoring_indexes.sql`, phải chạy lại trên DB). |
