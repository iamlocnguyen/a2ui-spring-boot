# A2UI Spring Boot (Layered Monolith)

**Spring Boot 4.2.0** + **Spring Data JPA** + **PostgreSQL 19** + **SpringDoc OpenAPI 3.2.1** (Java 25, Maven Wrapper `3.9.13`), tổ chức gọn theo kiến trúc **Layered Monolith** 1 module Maven với đúng 6 package dưới `com.a2ui.springboot`:

- `A2uiSpringBootApplication.java`: Spring Boot entrypoint tại root package `com.a2ui.springboot`.
- `config/`: `JpaConfig` (`@EnableJpaAuditing`, `Clock`), `WebConfig` (`VIA_DTO`, CORS, OpenAPI).
- `controller/`: `ChatApiController` (base mapping `404`/`409` cục bộ cho chat), `ChatSessionController`, `ChatMessageController`.
- `service/`: `ChatDtoMapper`, `ChatSessionService`, `ChatMessageService`, `ChatSessionNotFoundException`.
- `repository/`: `ChatSessionRepository`, `ChatMessageRepository`.
- `entity/`: `ChatSession`, `ChatMessage`, `ChatConstraints`, `ChatSessionStatus`, `ChatMessageSender`, `ChatSessionAlreadyClosedException`.
- `dto/`: `CreateChatSessionRequest`, `SendChatMessageRequest`, `ChatSessionResponse`, `ChatMessageResponse`.

## Chạy bằng môi trường cô lập (`..\env\`)

Cách khuyến nghị (tự compile + khởi động PostgreSQL + chạy Spring Boot):

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File d:\lab\a2ui\env\scripts\dev-up.ps1
```

Hoặc chạy thủ công trong shell đã nạp `env\scripts\env.ps1`:

```powershell
. d:\lab\a2ui\env\scripts\env.ps1
cd d:\lab\a2ui\spring-boot
.\mvnw.cmd spring-boot:run
```

## API chính
- `POST /api/chat-sessions`: mở phiên chat mới (hỗ trợ header `Idempotency-Key`, `title` tùy chọn).
- `GET /api/chat-sessions` (`?page=0&size=20`): danh sách phiên chat mới nhất trước (`PagedModel`).
- `GET /api/chat-sessions/{id}` & `PATCH /api/chat-sessions/{id}/close`: xem chi tiết & đóng phiên.
- `POST /api/chat-sessions/{sessionId}/messages` & `GET /api/chat-sessions/{sessionId}/messages`: gửi & xem tin nhắn.
- Swagger UI: `http://127.0.0.1:8080/swagger-ui/index.html`
- OpenAPI spec: `http://127.0.0.1:8080/v3/api-docs`

## Chạy test

```powershell
. d:\lab\a2ui\env\scripts\env.ps1
& d:\lab\a2ui\env\scripts\db-start.ps1
cd d:\lab\a2ui\spring-boot
.\mvnw.cmd test
```
