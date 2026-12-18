package ffdd.opsconsole.shared.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ffdd.opsconsole.common.api.OpsAdminApi;
import ffdd.opsconsole.shared.admin.AdminIdentities.Identity;
import ffdd.opsconsole.shared.api.ApiResult;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.springframework.core.MethodParameter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * Project only explicitly named references in the authorized admin response. Never enrich the
 * shared App DTOs, stored snapshots, nested command parameters or arbitrary user-supplied JSON.
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE - 10)
public final class AdminIdentityWeb implements ResponseBodyAdvice<Object> {
    private static final Pattern PARAMETER = Pattern.compile("\\{[^}]+}");
    private final ObjectMapper json;
    private final AdminIdentities admins;

    public AdminIdentityWeb(ObjectMapper json, AdminIdentities admins) {
        this.json = json.copy().configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false);
        this.admins = admins;
    }

    @Override
    public boolean supports(MethodParameter type, Class<? extends HttpMessageConverter<?>> converter) {
        return type.getParameterType() == Object.class || ApiResult.class.isAssignableFrom(type.getParameterType())
                || org.springframework.http.ResponseEntity.class.isAssignableFrom(type.getParameterType());
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter type, MediaType mediaType,
            Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request, ServerHttpResponse response) {
        if (!(body instanceof ApiResult<?> result) || result.getData() == null
                || !(request instanceof ServletServerHttpRequest servlet)) return body;
        Object handler = servlet.getServletRequest().getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (!(handler instanceof String pattern) || !pattern.startsWith(OpsAdminApi.ADMIN_PREFIX + "/")) return body;
        String route = PARAMETER.matcher(pattern.substring(OpsAdminApi.ADMIN_PREFIX.length())).replaceAll("{}");
        if (result.getCode() == 409 && "SUPPORT_SESSION_BUSY".equals(result.getMessage())
                && route.startsWith("/content/conversations")
                && result.getData() instanceof ffdd.opsconsole.content.application.SupportSessionService.State) {
            route = "/content/support-workbench/customers/{}/session-hold";
        } else if (result.getCode() != 0) return body;
        Consumer<Projection> project = projection(route);
        if (project == null) return body;
        // C1 may include a large, complete ledger. Only the two audit sections need projection.
        if (route.equals("/users/profiles/{}/360") && result.getData() instanceof Map<?, ?> data) {
            if (!data.containsKey("audit") && !data.containsKey("engagement")) return body;
            var copy = new LinkedHashMap<Object, Object>(data);
            ObjectNode parts = json.createObjectNode();
            for (String key : new String[]{"audit", "engagement"}) {
                if (data.get(key) != null) parts.set(key, json.valueToTree(data.get(key)));
            }
            project.accept(new Projection(parts));
            parts.fields().forEachRemaining(e -> copy.put(e.getKey(), e.getValue()));
            return new ApiResult<>(result.getCode(), result.getMessage(), copy);
        }
        JsonNode root = json.valueToTree(result.getData());
        project.accept(new Projection(root));
        return new ApiResult<>(result.getCode(), result.getMessage(), root);
    }

    private Consumer<Projection> projection(String route) {
        return switch (route) {
            case "/platform/audit/overview" -> p -> {
                p.each("recentLogs", p::audit);
                p.each("operationQueue.giftCodeBatch", p::batch);
            };
            case "/platform/audit/logs", "/platform/audit/logs/trace/{}" -> p -> {
                p.each("", p::audit);
                p.each("records", p::audit);
            };
            case "/platform/audit/operations", "/platform/audit/operations/proposals/by-idempotency-key",
                    "/platform/audit/operations/proposals/by-operation-id", "/platform/audit/operations/{}/approve",
                    "/platform/audit/operations/{}/reject", "/platform/audit/operations/{}/withdraw",
                    "/platform/audit/operations/{}", "/growth/gift-codes/proposals/{}" -> p -> {
                p.each("giftCodeBatch", p::batch);
                p.each("records.giftCodeBatch", p::batch);
                p.each("ticket.giftCodeBatch", p::batch);
            };
            case "/platform/business-calendar" -> p -> p.logins("pending history", "operator");
            case "/developer/access-requests", "/developer/access-requests/{}/approve",
                    "/developer/access-requests/{}/reject", "/developer/access-requests/{}/revoke" ->
                    p -> p.eachAndRecords(row -> p.reference(row, "reviewer", "reviewer"));
            case "/risk/radar/signals", "/risk/radar/signals/{}", "/risk/radar/signals/{}/status" ->
                    p -> p.eachAndRecords(row -> p.login(row, "handledBy"));
            case "/risk/alert-subscription" -> p -> p.each("", row -> p.alias(row, "subscriber", "subscriberAlias"));
            case "/overview/daily-report", "/overview/daily-report/remarks", "/overview/daily-report/remarks/{}" -> p -> {
                for (String path : new String[]{"remarks", ""}) p.each(path, remark -> {
                    for (String field : new String[]{"createdBy", "updatedBy"}) {
                        if (remark.get(field) instanceof ObjectNode row && row.has("account")) {
                            p.putAlias(row, "alias", p.directory().resolve(null, row.path("account").asText(null),
                                    p.at(remark, field)));
                        }
                    }
                });
            };
            case "/users/profiles/{}/360" -> p -> {
                p.each("audit", p::audit);
                p.each("engagement.activityAudit", row -> {
                    if (adminActor(row)) p.putAlias(row, "actorAlias", p.actor(row, "actorUsername"));
                });
            };
            case "/users/account-actions/accounts", "/users/account-actions/overview",
                    "/users/account-actions/accounts/{}/context" -> p -> {
                p.logins("records controlFacts controlFact", "freezeOperator");
                p.logins("impersonations", "operator", "endedBy");
                p.logins("accountLists", "createdBy");
            };
            case "/users/asset-adjustments", "/users/asset-adjustments/{}", "/users/asset-adjustments/{}/approve",
                    "/users/asset-adjustments/{}/reject", "/users/asset-adjustments/{}/withdraw" ->
                    p -> p.logins("records adjustment", "maker", "checker");
            case "/users/security/payment-password-policy", "/users/security/payment-password-policy/commands/{}",
                    "/users/security/payment-password-records/{}", "/users/security/payment-password-records/commands/{}",
                    "/users/security/payment-password-records/{}/release",
                    "/content/support-workbench/customers/{}/payment-password/records/{}",
                    "/content/support-workbench/customers/{}/payment-password/records/commands/{}",
                    "/content/support-workbench/customers/{}/payment-password/records/{}/release" -> p -> {
                p.logins("", "updatedBy");
                p.logins("audit", "operator");
            };
            case "/users/robots", "/users/robots/options", "/users/robots/{}", "/users/robots/{}/profile",
                    "/users/robots/{}/support-agent" -> p -> {
                for (String path : new String[]{"records.supportAgent", "supportAgent", "supportAgents"})
                    p.each(path, row -> p.account(row, "id"));
            };
            case "/users/robots/{}/ambassador-applications", "/users/robots/ambassador-applications/pending",
                    "/users/robots/ambassador-applications/{}/approve", "/users/robots/ambassador-applications/{}/reject" ->
                    p -> p.eachAndRecords(row -> p.login(row, "decidedBy"));
            case "/finance/fx-quote" -> p -> {
                p.logins("history", "operator");
                p.logins("approval", "submittedBy");
            };
            case "/finance/payout-vnd/config" -> p -> p.logins("", "lastUpdatedBy");
            case "/devices/orders", "/devices/orders/{}" -> p -> {
                p.logins("history", "operator");
                p.logins("records.pendingApproval pendingApproval", "submittedBy");
            };
            case "/teams/promotion-log", "/teams/reward-payouts" -> p -> p.logins("items", "operator");
            case "/commissions", "/teams/commissions" -> p -> p.logins("operationHistory activeSuspensions", "operator");
            case "/market/nex/curve" -> p -> p.logins("objectStates", "pendingOperator");
            case "/market/nex/genesis/operations" -> p -> p.logins("simulations", "operator");
            case "/growth/trials" -> p -> p.logins("sessions.pendingApproval", "submittedBy");
            case "/growth/quest-events/tasks" -> p -> p.logins(
                    "pendingApprovals.* pendingMissionCreations dayOneTasks.pendingApproval weeklyTier1.pendingApproval "
                    + "weeklyTier2.pendingApproval taskContracts.pendingApproval", "submittedBy");
            case "/growth/promotions/{}", "/growth/promotions/{}/versions", "/growth/promotions/{}/versions/{}",
                    "/growth/promotion-policies", "/growth/promotion-policies/{}/versions/{}" -> p -> {
                for (String where : new String[]{"", "current.", "items."}) {
                    p.each(where + "approvedByAdmin", row -> p.account(row, "id"));
                    p.each(where + "publishedByAdmin", row -> p.account(row, "id"));
                }
            };
            case "/growth/gift-codes/batches", "/growth/gift-codes/batches/{}" -> p -> {
                p.each("items", p::batch);
                p.each("", p::batch);
            };
            case "/growth/vouchers" -> p -> p.logins("vouchers.pendingApproval", "submittedBy");
            case "/growth/referral-rewards" -> p -> p.each("recentSettlements", row -> {
                p.alias(row, "proposerAccount", "proposerAlias");
                p.alias(row, "approverAccount", "approverAlias");
            });
            case "/content/trust-disclosure/overview" -> p -> {
                p.logins("trustSectionVersions", "operator");
                p.logins("jurisdictionCatalog", "lastOperator");
            };
            case "/content/trust-documents" -> p -> p.logins("documents", "updatedBy");
            case "/content/website/overview", "/content/website/config", "/content/website/rollback" ->
                    p -> p.logins("revisions", "actor");
            case "/content/important-notices/templates", "/content/important-notices/templates/{}" -> p -> {
                p.each("templates", p::notice);
                p.each("", p::notice);
            };
            case "/emergency/geo-block" -> p -> p.logins("blocked limited countries recentChanges", "operator");
            case "/emergency/sop/playbooks" -> p -> p.logins("executions", "operator");
            case "/risk/multi-account/overview" -> p -> {
                p.logins("clusters.records.pendingApproval", "submittedBy");
                p.logins("whitelist.records", "operator");
            };
            case "/risk/arbitrage/overview" -> p -> p.logins("views.rows.pendingApproval", "submittedBy");
            case "/risk/scoring/overview", "/risk/scoring/users/{}" -> p -> {
                p.logins("model draft modelHistory", "createdBy", "publishedBy");
                p.logins("overrides.records history", "operator");
            };
            case "/content/support-agents" -> p -> {
                p.each("agents", row -> p.account(row, "adminId"));
                p.each("transferTargets", p::transfer);
            };
            case "/content/support-agents/page" -> p -> p.each("records", row -> p.account(row, "adminId"));
            case "/content/support-agents/{}/profile", "/content/support-agents/{}/qualifications",
                    "/content/support-agents/groups/members/{}" -> p -> p.each("", row -> p.account(row, "adminId"));
            case "/content/conversations/transfer-targets" -> p -> p.each("", p::transfer);
            case "/content/support-agents/groups" -> p -> p.each("", row -> p.reference(row, "supervisor", "supervisorAdminId"));
            case "/content/support-agents/groups/supervisors" -> p -> p.each("items", row -> p.account(row, "adminId"));
            case "/content/support-workbench/customers", "/content/support-workbench/customers/team-stats" ->
                    p -> p.each("customers.records", p::agent);
            case "/content/support-workbench/customers/{}" -> p -> {
                p.each("customer", p::agent);
                p.each("profile.service.data", p::agent);
                p.each("profile.annotations.data.notes", p::note);
            };
            case "/content/support-workbench/customers/{}/maintenance", "/content/support-workbench/customers/{}/maintenance/history",
                    "/content/support-workbench/performance/details" -> p -> {
                for (String path : new String[]{"cycles", "executions", "records"})
                    p.each(path, row -> p.reference(row, "agent", "agentAdminId"));
            };
            case "/content/support-workbench/performance-exports", "/content/support-workbench/performance-exports/{}",
                    "/content/support-workbench/performance-exports/command-receipt" -> p -> {
                for (String path : new String[]{"", "records", "items", "batch.items"}) p.each(path, row -> {
                    if (row.has("requesterName")) p.reference(row, "requester", "requesterId");
                    if (row.has("reviewerName")) p.reference(row, "reviewer", "reviewerId");
                });
            };
            case "/content/support-workbench/customers/{}/session-hold" ->
                    p -> p.each("holder", row -> p.account(row, "adminId"));
            case "/content/conversations", "/content/conversations/inbox" -> p -> {
                p.each("records.holder", row -> p.account(row, "adminId"));
                p.each("history", p::owner);
                p.eachAndRecords(p::owner);
            };
            case "/content/conversations/{}", "/content/conversations/{}/messages" -> p -> {
                p.each("conversation", p::owner);
                p.each("writeState", row -> {
                    p.reference(row, "threadOwnerAgent", "threadOwnerAgentId");
                    p.reference(row, "currentAssignmentAgent", "currentAssignmentAgentId");
                });
                p.each("messages", row -> {
                    if ("agent".equalsIgnoreCase(row.path("senderType").asText())
                            && "VERIFIED".equals(row.path("authorConfidence").asText())) {
                        p.reference(row, "sender", "senderId");
                    }
                });
                p.each("customerProfile.notes", p::note);
                p.each("customerProfile.groups.annotations.data.notes", p::note);
                p.each("customerProfile.groups.service.data", p::agent);
            };
            case "/content/conversations/{}/replies", "/content/conversations/{}/status",
                    "/content/conversations/{}/archive", "/content/conversations/archive/batch" -> p -> p.each("", p::owner);
            case "/content/conversations/{}/customer-notes" -> p -> p.each("", p::note);
            case "/content/support-agents/welcome-message" -> p -> p.logins("", "updatedBy");
            case "/content/support-workbench/commands/{}" -> p -> p.each("result.data", row -> {
                p.owner(row);
                p.note(row);
                p.login(row, "updatedBy");
            });
            default -> null;
        };
    }

    private static boolean adminActor(ObjectNode row) {
        return "ADMIN".equalsIgnoreCase(row.path("actorType").asText());
    }

    private final class Projection {
        private final JsonNode root;
        private AdminIdentities.Directory directory;

        Projection(JsonNode root) {
            this.root = root;
        }

        private AdminIdentities.Directory directory() {
            if (directory == null) directory = admins.load();
            return directory;
        }

        private void each(String path, Consumer<ObjectNode> visit) {
            walk(root, path.isEmpty() ? new String[0] : path.split("\\."), 0, visit);
        }

        private void walk(JsonNode node, String[] path, int i, Consumer<ObjectNode> visit) {
            if (node == null || node.isNull()) return;
            if (node.isArray()) {
                node.forEach(child -> walk(child, path, i, visit));
            } else if (node instanceof ObjectNode row) {
                if (i == path.length) visit.accept(row);
                else if (path[i].equals("*")) row.forEach(child -> walk(child, path, i+1, visit));
                else walk(row.get(path[i]), path, i+1, visit);
            }
        }

        private void eachAndRecords(Consumer<ObjectNode> visit) {
            each("", visit);
            each("records", visit);
        }

        private Long id(ObjectNode row, String field) {
            long value = row.path(field).asLong();
            return value > 0 ? value : null;
        }

        private LocalDateTime at(ObjectNode row, String field) {
            String time = switch (field) {
                case "freezeOperator" -> "frozenAt";
                case "handledBy" -> "handledAt";
                case "endedBy" -> "endedAt";
                case "checker" -> "reviewedAt";
                case "updatedBy", "lastUpdatedBy" -> "updatedAt";
                case "publishedBy" -> "publishedAt";
                case "submittedBy" -> "submittedAt";
                default -> "createdAt";
            };
            for (String key : new String[]{time, "createdAt", "at", "submittedAt", "updatedAt", "ts", "time"}) {
                String date = row.path(key).asText("");
                if (date.length() < 19) continue;
                try {
                    return LocalDateTime.parse(date.substring(0, 19).replace(' ', 'T'));
                } catch (java.time.format.DateTimeParseException invalid) {
                    // A malformed timestamp must not bind an old record to a reused login.
                    return LocalDateTime.MIN;
                }
            }
            return null;
        }

        private Identity actor(ObjectNode row, String field) {
            return directory().resolveActor(id(row, "actorId"), row.path(field).asText(null), at(row, field));
        }

        private void audit(ObjectNode row) {
            if (adminActor(row)) row.set("actorIdentity", json.valueToTree(actor(row, "actorUsername")));
        }

        private void reference(ObjectNode row, String field, String idField) {
            if (row.has(idField)) row.set(field + "Identity", json.valueToTree(directory().resolveActor(id(row, idField), null, null)));
        }

        private void logins(String paths, String... fields) {
            for (String path : paths.split(" ")) each(path, row -> {
                for (String field : fields) login(row, field);
            });
        }

        private void login(ObjectNode row, String field) {
            if (!row.has(field) || row.has(field + "Identity")) return;
            String login = row.path(field).asText(null);
            Identity person = directory().resolveActor(id(row, field + "Id"), login, at(row, field));
            row.set(field + "Identity", json.valueToTree(person));
        }

        private void batch(ObjectNode row) {
            login(row, "maker");
            login(row, "checker");
        }

        private void account(ObjectNode row, String idField) {
            Long key = id(row, idField);
            if (key == null) return;
            Identity person = directory().byId(key);
            if (person == null) return;
            if (!row.has("username") && !row.has("agentAccount") && !row.has("account"))
                row.put("username", person.account());
            putAlias(row, "alias", person);
        }

        private void alias(ObjectNode row, String field, String output) {
            if (row.has(field)) putAlias(row, output, directory().resolve(null, row.path(field).asText(null), at(row, field)));
        }

        private void putAlias(ObjectNode row, String field, Identity person) {
            row.put(field, person == null ? null : person.alias());
        }

        private void notice(ObjectNode row) {
            if (row.has("updatedBy")) putAlias(row, "updatedByAlias", directory().byId(id(row, "updatedBy")));
        }

        private void transfer(ObjectNode row) {
            if ("agent".equalsIgnoreCase(row.path("targetType").asText())) account(row, "targetId");
        }

        private void agent(ObjectNode row) {
            if (!row.has("agentAdminId")) return;
            if (row.has("agentAccount")) putAlias(row, "agentAlias", directory().byId(id(row, "agentAdminId")));
            else reference(row, "agent", "agentAdminId");
        }

        private void note(ObjectNode row) {
            reference(row, "author", "authorId");
        }

        private void owner(ObjectNode row) {
            reference(row, "ownerAgent", "ownerAgentId");
        }
    }
}
