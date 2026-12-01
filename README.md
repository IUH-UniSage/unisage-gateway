# API Gateway

Spring Cloud Gateway đứng trước 2 service backend, chịu trách nhiệm xác thực JWT và route request:

| Route prefix (client gọi vào)   | Forward tới                          |
|----------------------------------|---------------------------------------|
| `/api/v1/master/admin/backups/**` | `backend-java` instance chạy backup job (`JAVA_BACKEND_OPS_URI`, mặc định = `JAVA_BACKEND_URI`) |
| `/api/v1/master/**`             | `backend-java` (`JAVA_BACKEND_URI`)   |
| `/api/v1/ai/**`                 | `backend-py` (`PYTHON_AI_URI`), tự gắn header `X-Internal-Secret` |

Mặc định chạy ở cổng **8400** (`SERVER_PORT`).

`/api/v1/master/auth/**` và `/api/v1/ai/chat/stream` là public (không cần Bearer token), các route còn lại yêu cầu `Authorization: Bearer <accessToken>`.

## Cấu hình môi trường

Copy `.env.example` thành `.ENV` rồi chỉnh giá trị cho phù hợp:

```bash
cp .env.example .ENV
```

| Biến                  | Ý nghĩa                                                                 |
|------------------------|--------------------------------------------------------------------------|
| `SERVER_PORT`          | Cổng gateway lắng nghe (mặc định `8400`)                                 |
| `CORS_ALLOWED_ORIGINS` | Danh sách origin (phân tách bằng dấu phẩy) được gọi API kèm cookie. Mặc định chỉ `http://localhost:3000,http://localhost:5173`. **Production bắt buộc set** origin public (vd. `https://unisage.bhub.id.vn`): sau Cloudflare/ingress gateway nhận `http`, nên request (kể cả WebSocket handshake) mang `Origin: https://...` bị coi là cross-origin và bị 403 nếu origin không có trong danh sách |
| `JAVA_BACKEND_URI`     | URL tới backend-java. Nếu gateway chạy Docker/devcontainer, dùng `host.docker.internal` thay vì `localhost` để reach được host |
| `JAVA_BACKEND_OPS_URI` | Tuỳ chọn. URL tới instance backend-java chạy backup job, chỉ dùng cho `/api/v1/master/admin/backups/**`. Trên k3s: `http://backend-0.backend-headless:8401`. Không set thì dùng `JAVA_BACKEND_URI` (như cũ); đừng set thành chuỗi rỗng |
| `PYTHON_AI_URI`        | URL tới backend-py, tương tự lưu ý trên                                  |
| `JWT_SECRET`           | Phải khớp với `JWT_SECRET` của backend-java                              |
| `INTERNAL_SECRET_KEY`  | Phải khớp với `INTERNAL_SECRET_KEY` của backend-py                       |

Với profile `prod` (`SPRING_PROFILES_ACTIVE=prod`) gateway từ chối khởi động nếu `JWT_SECRET` hoặc `INTERNAL_SECRET_KEY` còn giá trị mặc định/ví dụ hoặc ngắn hơn 32 ký tự, hoặc nếu `JAVA_BACKEND_URI`/`JAVA_BACKEND_OPS_URI`/`PYTHON_AI_URI` trỏ tới `localhost`/`127.0.0.1`/`host.docker.internal`.

## Health check

Chỉ endpoint `health` của Spring Boot Actuator được expose, trên cùng cổng với gateway, không cần token:

| Endpoint                     | Dùng cho                 |
|------------------------------|--------------------------|
| `/actuator/health/liveness`  | Kubernetes liveness probe |
| `/actuator/health/readiness` | Kubernetes readiness probe |
| `/actuator/health`           | Kiểm tra tổng quát        |

Readiness chỉ phản ánh trạng thái của chính gateway, **không** phụ thuộc backend-java hay backend-py đang chạy.

## Request ID (`X-Request-ID`)

Mọi request (kể cả 401/404/5xx do gateway tự trả và CORS preflight) đều có một request ID, do `RequestIdFilter` gắn trước mọi filter khác:

- Client gửi `X-Request-ID` khớp `^[A-Za-z0-9._-]{8,64}$` thì giữ nguyên, ngược lại (thiếu hoặc sai định dạng) gateway sinh UUID v4.
- ID được forward xuống backend-java/backend-py và trả về browser trong header `X-Request-ID` (đã expose qua CORS để frontend đọc được).
- Mỗi request ghi đúng một dòng access log (logger `com.unisage.gateway.access`, INFO nếu status < 500, ERROR nếu >= 500; health probe ở DEBUG):
  `requestId=<id> method=GET path=/api/v1/... status=200 durationMs=12`. Log của Spring cho request đó có prefix `[<id>]`.

User báo lỗi kèm ID thì `grep <id>` trên log của gateway, backend-java và backend-py.

## Chạy bằng IDE

```bash
./mvnw spring-boot:run
```

## Chạy bằng Docker

```bash
./mvnw clean package -DskipTests
docker compose up -d --build
```

## Chạy bằng Dev Container (VS Code)

Mở thư mục này bằng "Reopen in Container". `postCreateCommand` chỉ tải dependency, **không tự chạy app** — sau khi container mở xong, chạy thủ công:

```bash
sh ./mvnw spring-boot:run
```

Vì gateway cần gọi được backend-java và backend-py, đảm bảo cả hai đang chạy (devcontainer riêng hoặc chạy trực tiếp trên host) và cổng của chúng đã được publish ra `localhost` trước khi test qua gateway.

## CI/CD

Một workflow duy nhất: `.github/workflows/pipeline.yml` (tên `pipeline`), chạy cho mọi PR vào `main` và mọi push lên `main`. Image build **một lần** ở đây, đẩy lên GHCR; deploy dùng đúng image đó, máy deploy không build nữa.

```
PR + push main:  lint, unit-test, security-scan, build-image  ->  ci
chỉ push main:   ci -> deploy -> smoke-test
mọi lần:         notify (Slack)
```

| Job             | Chạy khi                    | Làm gì |
|-----------------|-----------------------------|--------|
| `lint`          | luôn                        | `./mvnw -B -q -DskipTests compile` |
| `unit-test`     | luôn                        | `./mvnw -B test`. Test fail thì tải surefire report ở mục Artifacts của run |
| `security-scan` | luôn                        | Trivy quét dependency trong `pom.xml`: lỗ hổng **CRITICAL** có bản vá thì chặn; HIGH chỉ in bảng |
| `build-image`   | luôn                        | `./mvnw -B -q -DskipTests package` rồi build `Dockerfile` và đẩy `ghcr.io/iuh-unisage/unisage-gateway` (main: tag `<sha7>` + `main`; PR cùng repo: `pr-<số PR>`; PR từ fork: chỉ build, không đẩy). Sau đó Trivy quét image (CRITICAL/HIGH, chỉ báo) |
| `ci`            | luôn                        | Job tổng: đỏ nếu một trong bốn job trên không xanh |
| `deploy`        | push `main`, `ci` xanh      | Gửi `repository_dispatch` (`svc: gateway`, `sha`, `request_id`) tới `IUH-UniSage/unisage-infra` rồi chờ run deploy bên đó xong (tối đa 30 phút, link run nằm ở Summary). Infra lỗi thì tự rollback |
| `smoke-test`    | sau `deploy`                | Gọi `https://unisage.bhub.id.vn`: trang web, `/api/v1/master/documents/public` (200), login (4xx, không phải 5xx), `/api/v1/ai/health/live` (401) |
| `notify`        | PR: khi `ci` đỏ; main: luôn | Slack. PR: báo job đỏ. main: `Deploy xong` kèm tag cũ → mới, commit, người bấm, link so sánh; hoặc báo lỗi ở bước nào và đã rollback hay chưa |

Check `ci` là required status check duy nhất của `main` (Settings → Branches), nên PR chỉ merge được khi `ci` xanh. Đừng đổi tên job `ci`: branch protection sẽ chờ mãi một check không còn tồn tại.

Test không cần `.ENV`: mọi biến đều có giá trị mặc định trong `application.yml`. Chạy giống CI ở local:

```bash
./mvnw -B test
```

Secret (Settings → Secrets and variables → Actions):

- `INFRA_DISPATCH_TOKEN`: fine-grained PAT trên repo `unisage-infra`, quyền Contents read/write và Actions read (gửi dispatch, đọc tag đang chạy, theo dõi run deploy). Thiếu thì `deploy` đỏ.
- `SLACK_DEPLOY_WEBHOOK_URL`: Slack incoming webhook. Không set thì `notify` bỏ qua.

PR từ fork không có secret: không đẩy image, không deploy, không gửi Slack.
