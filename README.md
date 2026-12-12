# A2UI Spring Boot

**Spring Boot 4.2.0** + **Spring Data JPA** + **PostgreSQL 19** + **Spring AI 2.0.3 (Google Gemini native)** (Java 25, Maven Wrapper), tổ chức gọn trong 1 module Maven với đúng **7 package** dưới `com.a2ui.springboot`:

- `A2uiSpringBootApplication.java`: Entrypoint + bean fallback khi chưa cấu hình `A2UI_LLM_API_KEY`.
- `config/`: `WebConfig` (CORS `/api/**`), `ChatUiSchemaInitializer` (FK `ON DELETE CASCADE` idempotent).
- `controller/`: `ChatController` (`/api/chat-sessions`), `ChatUiController` (`/ui`, `/state`), `A2uiCatalogController` (`/api/a2ui/catalog`).
- `service/`: `ChatService`, `ChatStreamService`, `ChatUiService`, `ChatStateService`, `LlmClient`, `A2uiYamlCodec`, `FenceSplitter`, `UiValidator`, `ReactUiConverter`.
- `repository/`: `ChatSessionRepository`, `ChatMessageRepository`, `ChatUiRepository`, `ChatStateRepository`.
- `entity/`: `ChatSession`, `ChatMessage`, `ChatUi`, `ChatState`, `MessageRole`.
- `dto/`: Java `record` DTOs (`CreateSessionRequest`, `SendMessageRequest`, `UiActionRequest`, `SendMessageResponse`, `SessionResponse`, `MessageResponse`, `UiResponse`, `StateResponse`, `ReplaceUiRequest`, `ReplaceStateRequest`, `A2uiCatalogResponse`).
- `exception/`: `ErrorCode`, `AppException`, `ResourceNotFoundException`, `InvalidInputException`, `ApiErrorResponse`, `GlobalExceptionHandler`.

## API chính

- `POST /api/chat-sessions`, `GET /api/chat-sessions`, `DELETE /api/chat-sessions/{id}`
- `GET /api/chat-sessions/{sessionId}/messages`
- `POST /api/chat-sessions/{sessionId}/messages` (đồng bộ — hỗ trợ `AUTO`, `/edit-ui`, `/edit-state`, và `action`)
- `POST /api/chat-sessions/{sessionId}/messages/stream` (SSE `text/event-stream`: `userMessage`, `delta`, `status`, `createSurface`, `updateComponents`, `updateDataModel`, `done`, `error`)
- `GET/PUT /api/chat-sessions/{sessionId}/messages/{messageId}/ui`
- `GET/PUT /api/chat-sessions/{sessionId}/messages/{messageId}/state`
- `GET /api/a2ui/catalog`

## Biên dịch bằng môi trường cô lập (`..\env\`)

```powershell
. d:\lab\a2ui\env\scripts\env.ps1
cd d:\lab\a2ui\spring-boot
.\mvnw.cmd clean compile
```
