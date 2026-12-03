# 🔐 Auth Service (OAuth2 & OpenID Connect 1.0)

O **Auth Service** é o provedor de identidade centralizado do sistema, implementado com **Spring Authorization Server**.

* **Porta Padrão:** `8081`
* **Stack:** Java 21, Spring Boot 3.4.1, Spring Authorization Server, PostgreSQL 15, RSA 2048-bit, RabbitMQ.

---

## 🚀 Endpoints Principais

### Fluxo OAuth2 / OIDC
* `GET /oauth2/authorize` - Fluxo de Autorização OIDC com tela de login e PKCE (sem tela de consentimento para o cliente `petshop-client`, que define `requireAuthorizationConsent(false)`).
* `POST /oauth2/token` - Emissão e renovação de tokens (Access Token JWT e Refresh Token em cookie `HttpOnly` com `Path=/oauth2`, `Secure=true` por padrão, `SameSite=Lax` e expiração explícita do cookie legado `Path=/oauth2/token`).
* `POST /oauth2/logout` / `POST /logout` - Encerramento de sessão com validação de `Origin`/`Referer`, revogação no servidor (`OAuth2AuthorizationService` via cookie `refresh_token` ou fallback `Authorization: Bearer`) e limpeza dos cookies `refresh_token` (`/oauth2` e `/oauth2/token`) e `JSESSIONID`. `POST /oauth2/logout` existe para atravessar a rota `/oauth2/**` do API Gateway e receber automaticamente o cookie `refresh_token` com `Path=/oauth2`.
* `GET /oauth2/jwks` - Conjunto público de chaves criptográficas (JWKS) para validação distribuída.

### Gestão de Contas & Handshake Frontend
* `POST /usuarios/register` - Cadastro de novos operadores com sanitização HTML contra XSS (`nome` de `3` a `100` caracteres sem `<>\r\n\p{Cntrl}` e senha forte de `8` a `72` caracteres).
* `GET /usuarios/me` - Handshake de sessão do frontend após F5 (suporta JWT via `oauth2ResourceServer` e Sessão de forma polimórfica; erros semânticos HTTP 401 e HTTP 403 com RFC 7807).
* `PATCH /usuarios/settings` - Atualização de preferências visuais do usuário (`theme`: `LIGHT`, `DARK`, `SYSTEM`; suporte polimórfico a JWT e Sessão; validação `@Valid` com HTTP 400).
* `POST /usuarios/forgot-password` - Solicitação de recuperação de senha com proteção anti-enumeração de contas (resposta neutra HTTP 200; isento de CSRF).
* `POST /usuarios/reset-password` - Redefinição pública de senha via token efêmero (`permitAll()`; isento de CSRF), exigindo senha forte (`8` a `72` caracteres) e revogando todas as autorizações OAuth2 ativas do usuário em `oauth2_authorization`.

---

## 📖 Documentação Detalhada

* 📑 **[Visão Geral da Arquitetura](../../docs/architecture/system-overview.md)**
* 🔐 **[Deep Dive: Segurança, Gestão de Identidade & Contratos RFC 7807](../../docs/domains/security.md)**
* 📑 **[ADR-0009: Arquitetura de Autenticação com Spring Authorization Server e RSA](../../docs/adr/0009-centralized-oauth2-oidc-and-stateless-resource-servers.md)**

---

## 🛠️ Variáveis de Ambiente Críticas

```properties
server.port=8081
# Chaves RSA obrigatórias fora dos perfis dev/test
JWT_PRIVATE_KEY="-----BEGIN RSA PRIVATE KEY..."
JWT_PUBLIC_KEY="-----BEGIN PUBLIC KEY..."
FRONTEND_BASE_URL="http://localhost:3000"
AUTH_OAUTH2_CLIENT_REDIRECT_URIS="http://localhost:3000/authorized"
AUTH_COOKIE_SECURE=true
SERVER_FORWARD_HEADERS_STRATEGY=none
AUTH_LOGIN_LOCKOUT_MAX_ATTEMPTS=5
AUTH_LOGIN_LOCKOUT_DURATION_MINUTES=15
AUTH_LOGIN_LOCKOUT_MAX_ENTRIES=10000
AUTH_LOGIN_LOCKOUT_TRUSTED_PROXY_HOPS=0
SPRINGDOC_ENABLED=false
MANAGEMENT_HEALTH_SHOW_DETAILS=when-authorized
SPRING_JPA_SHOW_SQL=false
# Obrigatórias (sem fallback)
RABBITMQ_DEFAULT_USER=guest
RABBITMQ_DEFAULT_PASS=guest
INITIAL_ADMIN_EMAIL="admin@petshop.com"
INITIAL_ADMIN_PASSWORD="admin_super_secret"
```
