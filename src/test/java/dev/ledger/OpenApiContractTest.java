package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledger.Api.Res;
import dev.ledger.Dtos.AccountAmountRequest;
import dev.ledger.Dtos.AccountView;
import dev.ledger.Dtos.Check;
import dev.ledger.Dtos.CreateAccountRequest;
import dev.ledger.Dtos.EntryView;
import dev.ledger.Dtos.HoldView;
import dev.ledger.Dtos.IntegrityReport;
import dev.ledger.Dtos.TransferView;
import dev.ledger.Dtos.TwoAccountRequest;
import dev.ledger.ReconciliationService.ItemView;
import dev.ledger.ReconciliationService.RunView;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;

/**
 * docs/openapi.yaml must say what the code does. Paths, methods, headers, request and response schemas, constraints and
 * error codes are compared with Spring's registered mappings, the Dtos records and the source, and real responses are
 * checked against the schemas they claim to follow.
 */
class OpenApiContractTest extends IntegrationTest {

    private static final Path SPEC_FILE = Path.of("docs", "openapi.yaml");
    private static final Path MAIN_SOURCES = Path.of("src", "main", "java", "dev", "ledger");

    /** Mappings of the framework itself that are deliberately not part of the API description. */
    private static final Set<String> UNDOCUMENTED_FRAMEWORK_PATHS = Set.of("/error", "/actuator", "/actuator/health/**");

    /** Schema name in the spec -> the Java type that defines its fields. */
    private static final Map<String, Class<?>> RECORD_SCHEMAS = Map.ofEntries(
            Map.entry("CreateAccountRequest", CreateAccountRequest.class),
            Map.entry("AccountAmountRequest", AccountAmountRequest.class),
            Map.entry("TwoAccountRequest", TwoAccountRequest.class),
            Map.entry("Account", AccountView.class),
            Map.entry("Entry", EntryView.class),
            Map.entry("Transfer", TransferView.class),
            Map.entry("Hold", HoldView.class),
            Map.entry("IntegrityReport", IntegrityReport.class),
            Map.entry("IntegrityCheck", Check.class),
            Map.entry("ReconciliationRun", RunView.class),
            Map.entry("ReconciliationItem", ItemView.class));

    /** Schemas that are not backed by a record. */
    private static final Set<String> OTHER_SCHEMAS = Set.of("Currency", "Problem", "Health");

    private static final Set<String> REQUEST_SCHEMAS = Set.of("CreateAccountRequest", "AccountAmountRequest", "TwoAccountRequest");

    private static Map<String, Object> spec;

    @Autowired
    ApplicationContext context;

    @BeforeAll
    static void loadSpec() throws IOException {
        try (var reader = Files.newBufferedReader(SPEC_FILE)) {
            spec = map(new Yaml().load(reader));
        }
    }

    // ---------- paths and methods ----------

    @Test
    void thePathsAndMethodsInTheSpecAreExactlyTheOnesSpringRegistered() {
        Set<String> inSpec = new TreeSet<>();
        for (var path : map(spec.get("paths")).entrySet()) {
            for (String method : map(path.getValue()).keySet()) {
                inSpec.add(method.toUpperCase() + " " + path.getKey());
            }
        }

        Set<String> inSpring = new TreeSet<>();
        for (var entry : handlers().entrySet()) {
            RequestMappingInfo info = entry.getKey();
            HandlerMethod handler = entry.getValue();
            Set<String> paths = info.getPathPatternsCondition().getPatternValues();
            boolean ours = handler.getBeanType().getPackageName().equals("dev.ledger");
            for (String path : paths) {
                if (!ours) {
                    if (path.equals("/actuator/health")) {
                        info.getMethodsCondition().getMethods().forEach(m -> inSpring.add(m.name() + " " + path));
                    } else {
                        assertThat(UNDOCUMENTED_FRAMEWORK_PATHS).as("unexpected framework mapping " + path).contains(path);
                    }
                    continue;
                }
                assertThat(info.getMethodsCondition().getMethods()).as("every handler names its method: " + path).isNotEmpty();
                info.getMethodsCondition().getMethods().forEach(m -> inSpring.add(m.name() + " " + path));
            }
        }

        assertThat(inSpec).as("spec has 15 operations").hasSize(15);
        assertThat(inSpec).as("in the spec but not registered in Spring").isSubsetOf(inSpring);
        assertThat(inSpring).as("registered in Spring but missing from the spec").isSubsetOf(inSpec);
    }

    @Test
    void theIdempotencyKeyHeaderIsDeclaredOnExactlyTheOperationsThatReadIt() {
        Set<String> withHeader = new TreeSet<>();
        Set<String> declared = new TreeSet<>();
        for (var entry : ledgerHandlers()) {
            String id = entry.method + " " + entry.path;
            boolean reads = Arrays.stream(entry.handler.getMethodParameters())
                    .map(p -> p.getParameterAnnotation(RequestHeader.class))
                    .anyMatch(h -> h != null && h.value().equals("Idempotency-Key"));
            if (reads) {
                withHeader.add(id);
            }
            if (parameters(entry.operation()).stream().anyMatch(p -> "Idempotency-Key".equals(p.get("name")) && "header".equals(p.get("in")))) {
                declared.add(id);
            }
        }
        assertThat(withHeader).hasSize(7);
        assertThat(declared).isEqualTo(withHeader);

        Map<String, Object> key = map(map(map(spec.get("components")).get("parameters")).get("IdempotencyKey"));
        assertThat(key.get("required")).isEqualTo(true);
        assertThat(map(key.get("schema"))).containsEntry("minLength", 1).containsEntry("maxLength", 128);
    }

    @Test
    void requestBodiesAndSuccessStatusesMatchTheHandlers() {
        for (var entry : ledgerHandlers()) {
            String id = entry.method + " " + entry.path;
            Map<String, Object> operation = entry.operation();

            Parameter body = Arrays.stream(entry.handler.getMethod().getParameters())
                    .filter(p -> p.isAnnotationPresent(RequestBody.class)).findFirst().orElse(null);
            if (body != null) {
                Map<String, Object> content = map(map(operation.get("requestBody")).get("content"));
                assertThat(content.keySet()).as(id).containsExactly("application/json");
                assertThat(schemaRef(map(content.get("application/json")).get("schema"))).as(id)
                        .isEqualTo(schemaNameOf(body.getType()));
            }

            Method method = entry.handler.getMethod();
            if (!method.getReturnType().getSimpleName().equals("ResponseEntity")) {
                ResponseStatus status = AnnotatedElementUtils.findMergedAnnotation(method, ResponseStatus.class);
                String expected = String.valueOf(status != null ? status.code().value() : 200);
                assertThat(successCodes(operation)).as(id + " success status").containsExactly(expected);
                Type returned = method.getGenericReturnType();
                Map<String, Object> schema = map(map(map(map(operation.get("responses")).get(expected)).get("content"))
                        .get("application/json"));
                Map<String, Object> returnedSchema = map(schema.get("schema"));
                if (returned instanceof ParameterizedType list) {
                    assertThat(returnedSchema.get("type")).as(id).isEqualTo("array");
                    assertThat(schemaRef(map(returnedSchema.get("items")))).as(id)
                            .isEqualTo(schemaNameOf((Class<?>) list.getActualTypeArguments()[0]));
                } else {
                    assertThat(schemaRef(returnedSchema)).as(id).isEqualTo(schemaNameOf((Class<?>) returned));
                }
            } else {
                assertThat(successCodes(operation)).as(id + " has one success status").hasSize(1);
            }
        }
    }

    @Test
    void theEntriesQueryParametersMatchTheHandler() throws Exception {
        Method method = AccountController.class.getDeclaredMethod("entries", UUID.class, int.class, Long.class);
        Map<String, Map<String, Object>> params = new LinkedHashMap<>();
        for (Map<String, Object> p : parameters(operation("get", "/accounts/{id}/entries"))) {
            params.put((String) p.get("name"), p);
        }
        assertThat(params.keySet()).containsExactlyInAnyOrder("id", "limit", "beforeId");
        String defaultLimit = method.getParameters()[1].getAnnotation(RequestParam.class).defaultValue();
        assertThat(map(params.get("limit").get("schema")))
                .containsEntry("default", Integer.parseInt(defaultLimit))
                .containsEntry("minimum", 1).containsEntry("maximum", 200);
        assertThat(method.getParameters()[2].getAnnotation(RequestParam.class).required()).isFalse();
        assertThat(params.get("beforeId").get("required")).isNotEqualTo(true);

        UUID alice = api.newAccount("CAD");
        assertThat(api.get("/accounts/" + alice + "/entries?limit=200").status()).isEqualTo(200);
        assertThat(api.get("/accounts/" + alice + "/entries?limit=201").status()).isEqualTo(400);
        assertThat(api.get("/accounts/" + alice + "/entries?limit=1").status()).isEqualTo(200);
        assertThat(api.get("/accounts/" + alice + "/entries?limit=0").status()).isEqualTo(400);
    }

    // ---------- schemas ----------

    @Test
    void everySchemaIsBackedByCodeAndEveryCodeTypeHasASchema() {
        Set<String> inSpec = new TreeSet<>(map(map(spec.get("components")).get("schemas")).keySet());
        Set<String> expected = new TreeSet<>(RECORD_SCHEMAS.keySet());
        expected.addAll(OTHER_SCHEMAS);
        assertThat(inSpec).isEqualTo(expected);
    }

    @Test
    void schemaFieldsAndTypesMatchTheRecords() {
        for (var schema : RECORD_SCHEMAS.entrySet()) {
            Class<?> type = schema.getValue();
            Map<String, Object> node = schema(schema.getKey());
            Map<String, Object> properties = map(node.get("properties"));
            RecordComponent[] components = type.getRecordComponents();

            assertThat(properties.keySet()).as(schema.getKey() + " fields")
                    .containsExactlyInAnyOrderElementsOf(Arrays.stream(components).map(RecordComponent::getName).toList());

            Set<String> required = new HashSet<>(strings(node.get("required")));
            for (RecordComponent c : components) {
                String what = schema.getKey() + "." + c.getName();
                Map<String, Object> property = resolve(map(properties.get(c.getName())));
                assertJsonType(what, c.getGenericType(), property);

                boolean mustBePresent = REQUEST_SCHEMAS.contains(schema.getKey())
                        ? has(c, NotNull.class) || has(c, NotBlank.class)
                        : true; // responses always write every field, null or not
                assertThat(required.contains(c.getName())).as(what + " required").isEqualTo(mustBePresent);
                if (c.getType().isPrimitive()) {
                    assertThat(typeNames(property)).as(what + " cannot be null").doesNotContain("null");
                }
            }
            assertThat(required).as(schema.getKey() + " required names real fields")
                    .isSubsetOf(Arrays.stream(components).map(RecordComponent::getName).toList());
        }
    }

    @Test
    void requestConstraintsMatchTheValidationAnnotations() {
        for (String name : REQUEST_SCHEMAS) {
            Map<String, Object> properties = map(schema(name).get("properties"));
            for (RecordComponent c : RECORD_SCHEMAS.get(name).getRecordComponents()) {
                String what = name + "." + c.getName();
                Map<String, Object> raw = map(properties.get(c.getName()));
                Map<String, Object> property = resolve(raw);

                Min min = c.getAccessor().getAnnotation(Min.class);
                Max max = c.getAccessor().getAnnotation(Max.class);
                assertThat(property.get("minimum") == null ? null : ((Number) property.get("minimum")).longValue())
                        .as(what + " minimum").isEqualTo(min == null ? null : min.value());
                assertThat(property.get("maximum") == null ? null : ((Number) property.get("maximum")).longValue())
                        .as(what + " maximum").isEqualTo(max == null ? null : max.value());

                Size size = c.getAccessor().getAnnotation(Size.class);
                assertThat(property.get("maxLength")).as(what + " maxLength").isEqualTo(size == null ? null : size.max());
                assertThat(property.get("minLength")).as(what + " minLength")
                        .isEqualTo(has(c, NotBlank.class) ? 1 : null);

                jakarta.validation.constraints.Pattern pattern = c.getAccessor().getAnnotation(jakarta.validation.constraints.Pattern.class);
                if (pattern == null) {
                    assertThat(property).as(what + " has no pattern or enum").doesNotContainKeys("pattern", "enum");
                } else if (pattern.regexp().matches("[A-Z]+(\\|[A-Z]+)+")) {
                    assertThat(strings(property.get("enum"))).as(what + " enum")
                            .containsExactlyInAnyOrder(pattern.regexp().split("\\|"));
                } else {
                    assertThat(property.get("pattern")).as(what + " pattern").isEqualTo("^" + pattern.regexp() + "$");
                }
            }
        }
        // the amount cap in the spec is the cap in the code
        Map<String, Object> amount = map(map(schema("AccountAmountRequest").get("properties")).get("amountMinor"));
        assertThat(((Number) amount.get("maximum")).longValue()).isEqualTo(Dtos.MAX_AMOUNT_MINOR);
    }

    // ---------- error codes ----------

    @Test
    void errorCodesAndStatusesMatchTheSource() throws IOException {
        Map<String, Integer> inCode = new TreeMap<>();
        Pattern thrown = Pattern.compile("HttpStatus\\.(\\w+),\\s*\"([A-Z_]+)\"");
        Pattern framework = Pattern.compile("case (\\d+) -> \"([A-Z_]+)\"");
        String defaultCode = null;
        try (Stream<Path> files = Files.list(MAIN_SOURCES)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String text = Files.readString(file);
                Matcher m = thrown.matcher(text);
                while (m.find()) {
                    inCode.put(m.group(2), HttpStatus.valueOf(m.group(1)).value());
                }
                m = framework.matcher(text);
                while (m.find()) {
                    inCode.put(m.group(2), Integer.parseInt(m.group(1)));
                }
                Matcher d = Pattern.compile("default -> \"([A-Z_]+)\"").matcher(text);
                if (d.find()) {
                    defaultCode = d.group(1);
                }
            }
        }
        assertThat(defaultCode).isEqualTo("ERROR");

        Map<String, Integer> inSpec = new TreeMap<>();
        map(map(spec.get("components")).get("x-error-codes")).forEach((k, v) -> inSpec.put(k, ((Number) v).intValue()));
        assertThat(inSpec).isEqualTo(inCode);

        List<String> enumValues = problemCodes();
        assertThat(enumValues).containsExactlyInAnyOrderElementsOf(
                Stream.concat(inCode.keySet().stream(), Stream.of("ERROR")).toList());
    }

    @Test
    void errorCodesNamedInEachResponseDescriptionBelongToThatStatus() {
        Map<String, Integer> codes = new TreeMap<>();
        map(map(spec.get("components")).get("x-error-codes")).forEach((k, v) -> codes.put(k, ((Number) v).intValue()));
        Pattern token = Pattern.compile("`([A-Z][A-Z_]+)`");
        int checked = 0;
        for (var path : map(spec.get("paths")).entrySet()) {
            for (var op : map(path.getValue()).entrySet()) {
                for (var response : map(map(op.getValue()).get("responses")).entrySet()) {
                    int status = Integer.parseInt(response.getKey());
                    if (status < 400 || path.getKey().startsWith("/actuator")) {
                        continue;
                    }
                    String where = op.getKey() + " " + path.getKey() + " " + status;
                    String description = (String) resolve(map(response.getValue())).get("description");
                    Set<String> named = new LinkedHashSet<>();
                    Matcher m = token.matcher(description);
                    while (m.find()) {
                        named.add(m.group(1));
                    }
                    assertThat(named).as(where + " names at least one error code").isNotEmpty();
                    for (String code : named) {
                        assertThat(codes).as(where + " names an unknown code " + code).containsKey(code);
                        assertThat(codes.get(code)).as(where + " " + code).isEqualTo(status);
                        checked++;
                    }
                }
            }
        }
        assertThat(checked).isGreaterThan(30);
    }

    // ---------- real traffic against the spec ----------

    @Test
    void realResponsesFollowTheSpec() {
        UUID alice = checked("post", "/accounts", api.post("/accounts", null, "{\"name\":\"Alice\",\"currency\":\"CAD\"}")).id();
        UUID bob = checked("post", "/accounts", api.post("/accounts", null, "{\"name\":\"Bob\",\"currency\":\"CAD\"}")).id();
        checked("post", "/accounts", api.post("/accounts", null, "{\"name\":\"\",\"currency\":\"EUR\"}"));
        checked("get", "/accounts/{id}", api.get("/accounts/" + alice));
        checked("get", "/accounts/{id}", api.get("/accounts/" + UUID.randomUUID()));
        checked("get", "/accounts/{id}", api.get("/accounts/nope"));

        String depositKey = Api.key();
        Res deposit = checked("post", "/deposits", api.post("/deposits", depositKey, Api.amountBody(alice, 50_000, "CAD")));
        Res replay = checked("post", "/deposits", api.post("/deposits", depositKey, Api.amountBody(alice, 50_000, "CAD")));
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.json()).isEqualTo(deposit.json());
        checked("post", "/deposits", api.post("/deposits", null, Api.amountBody(alice, 5, "CAD")));
        checked("post", "/deposits", api.post("/deposits", depositKey, Api.amountBody(alice, 51, "CAD")));
        checked("post", "/deposits", api.post("/deposits", Api.key(), Api.amountBody(alice, 5, "USD")));
        checked("post", "/withdrawals", api.post("/withdrawals", Api.key(), Api.amountBody(alice, 1_000, "CAD")));
        checked("post", "/withdrawals", api.post("/withdrawals", Api.key(), Api.amountBody(alice, 99_999_999, "CAD")));

        Res transfer = checked("post", "/transfers", api.transfer(alice, bob, 2_000));
        checked("post", "/transfers", api.transfer(alice, alice, 2_000));
        checked("post", "/transfers", api.transfer(alice, bob, 99_999_999));
        checked("post", "/transfers", api.post("/transfers", Api.key(), Api.twoBody(alice, bob, 5, "USD")));
        checked("get", "/transfers/{id}", api.get("/transfers/" + transfer.id()));
        checked("get", "/transfers/{id}", api.get("/transfers/" + UUID.randomUUID()));
        checked("get", "/accounts/{id}/entries", api.get("/accounts/" + bob + "/entries"));
        checked("get", "/accounts/{id}/entries", api.get("/accounts/" + bob + "/entries?limit=0"));

        Res reversal = checked("post", "/transfers/{id}/reversal", api.post("/transfers/" + transfer.id() + "/reversal", Api.key(), ""));
        checked("post", "/transfers/{id}/reversal", api.post("/transfers/" + transfer.id() + "/reversal", Api.key(), ""));
        checked("post", "/transfers/{id}/reversal", api.post("/transfers/" + reversal.id() + "/reversal", Api.key(), ""));
        checked("post", "/transfers/{id}/reversal", api.post("/transfers/" + UUID.randomUUID() + "/reversal", Api.key(), ""));

        Res hold = checked("post", "/holds", api.post("/holds", Api.key(), Api.twoBody(alice, bob, 3_000, "CAD")));
        checked("post", "/holds", api.post("/holds", Api.key(), Api.twoBody(alice, alice, 3_000, "CAD")));
        checked("post", "/holds/{id}/capture", api.post("/holds/" + hold.id() + "/capture", Api.key(), ""));
        checked("post", "/holds/{id}/capture", api.post("/holds/" + hold.id() + "/capture", Api.key(), ""));
        checked("post", "/holds/{id}/capture", api.post("/holds/" + UUID.randomUUID() + "/capture", Api.key(), ""));
        Res second = api.hold(alice, bob, 1_000);
        String releaseKey = Api.key();
        checked("post", "/holds/{id}/release", api.post("/holds/" + second.id() + "/release", releaseKey, ""));
        Res releaseReplay = checked("post", "/holds/{id}/release", api.post("/holds/" + second.id() + "/release", releaseKey, ""));
        assertThat(releaseReplay.replayed()).isTrue();
        checked("post", "/holds/{id}/release", api.post("/holds/" + second.id() + "/release", Api.key(), ""));
        checked("post", "/holds/{id}/release", api.post("/holds/" + UUID.randomUUID() + "/release", Api.key(), ""));

        checked("get", "/integrity", api.get("/integrity"));
        checked("get", "/actuator/health", api.get("/actuator/health"));

        String csv = "reference,kind,amount_minor,currency\n" + deposit.id() + ",DEPOSIT,50000,CAD\nunknown-ref,DEPOSIT,5,CAD\n";
        Res run = checked("post", "/reconciliations", api.postCsv("/reconciliations?date=2019-03-04", csv.getBytes()));
        assertThat(run.json().path("items")).isNotEmpty();
        checked("post", "/reconciliations", api.postCsv("/reconciliations?date=2019-03-04", "bad\n".getBytes()));
        checked("post", "/reconciliations", api.postCsv("/reconciliations?date=2999-01-01", csv.getBytes()));
        checked("get", "/reconciliations/{id}", api.get("/reconciliations/" + run.id()));
        checked("get", "/reconciliations/{id}", api.get("/reconciliations/" + UUID.randomUUID()));
    }

    /** The status must be one the spec lists for this operation, the body must follow that response's schema. */
    private Res checked(String method, String template, Res res) {
        String where = method.toUpperCase() + " " + template + " -> " + res.status() + " " + res.raw();
        Map<String, Object> operation = operation(method, template);
        Map<String, Object> responses = map(operation.get("responses"));
        assertThat(responses).as(where + ": status is documented").containsKey(String.valueOf(res.status()));
        Map<String, Object> response = resolve(map(responses.get(String.valueOf(res.status()))));
        Map<String, Object> content = map(response.get("content"));
        assertThat(content).as(where + ": has a body schema").isNotEmpty();
        Map<String, Object> schema = map(map(content.values().iterator().next()).get("schema"));
        assertConforms(where, res.json(), schema);
        if (res.replayed()) {
            assertThat(map(response.get("headers"))).as(where + ": replay header is documented").containsKey("Idempotent-Replayed");
        }
        if (res.status() >= 400) {
            assertThat(problemCodes()).as(where).contains(res.code());
        }
        return res;
    }

    /** A small JSON Schema check: object fields (no extras, all required present), arrays, primitive types, enums. */
    private void assertConforms(String where, JsonNode value, Map<String, Object> rawSchema) {
        Map<String, Object> schema = resolve(rawSchema);
        List<String> types = typeNames(schema);
        if (value.isNull()) {
            assertThat(types).as(where + " may be null").contains("null");
            return;
        }
        if (schema.containsKey("enum")) {
            assertThat(strings(schema.get("enum"))).as(where + " enum").contains(value.asString());
        }
        if (types.contains("object")) {
            assertThat(value.isObject()).as(where + " is an object").isTrue();
            Map<String, Object> properties = map(schema.get("properties"));
            for (String name : value.propertyNames()) {
                assertThat(properties).as(where + " has undocumented field " + name).containsKey(name);
                assertConforms(where + "." + name, value.get(name), map(properties.get(name)));
            }
            assertThat(strings(schema.get("required"))).as(where + " required fields present")
                    .allSatisfy(r -> assertThat(value.has(r)).as(r).isTrue());
        } else if (types.contains("array")) {
            assertThat(value.isArray()).as(where + " is an array").isTrue();
            value.forEach(item -> assertConforms(where + "[]", item, map(schema.get("items"))));
        } else if (types.contains("integer")) {
            assertThat(value.isIntegralNumber()).as(where + " is an integer").isTrue();
            if (schema.get("minimum") != null) {
                assertThat(value.asLong()).isGreaterThanOrEqualTo(((Number) schema.get("minimum")).longValue());
            }
        } else if (types.contains("boolean")) {
            assertThat(value.isBoolean()).as(where + " is a boolean").isTrue();
        } else if (types.contains("string")) {
            assertThat(value.isString()).as(where + " is a string").isTrue();
            if ("uuid".equals(schema.get("format"))) {
                UUID.fromString(value.asString());
            }
            if ("date-time".equals(schema.get("format"))) {
                Instant.parse(value.asString());
            }
            if ("date".equals(schema.get("format"))) {
                LocalDate.parse(value.asString());
            }
        }
    }

    // ---------- helpers ----------

    private record Handler(String method, String path, HandlerMethod handler, OpenApiContractTest test) {
        Map<String, Object> operation() {
            return test.operation(method.toLowerCase(), path);
        }
    }

    private Map<RequestMappingInfo, HandlerMethod> handlers() {
        Map<RequestMappingInfo, HandlerMethod> all = new LinkedHashMap<>();
        context.getBeansOfType(RequestMappingInfoHandlerMapping.class).values()
                .forEach(mapping -> all.putAll(mapping.getHandlerMethods()));
        return all;
    }

    private List<Handler> ledgerHandlers() {
        List<Handler> result = new ArrayList<>();
        handlers().forEach((info, handler) -> {
            if (handler.getBeanType().getPackageName().equals("dev.ledger")) {
                for (String path : info.getPathPatternsCondition().getPatternValues()) {
                    info.getMethodsCondition().getMethods().forEach(m -> result.add(new Handler(m.name(), path, handler, this)));
                }
            }
        });
        return result;
    }

    Map<String, Object> operation(String method, String path) {
        Map<String, Object> item = map(map(spec.get("paths")).get(path));
        assertThat(item).as("spec has path " + path).isNotEmpty();
        Map<String, Object> operation = map(item.get(method));
        assertThat(operation).as("spec has " + method + " " + path).isNotEmpty();
        return operation;
    }

    private static List<Map<String, Object>> parameters(Map<String, Object> operation) {
        List<Map<String, Object>> result = new ArrayList<>();
        Object list = operation.get("parameters");
        if (list instanceof List<?> items) {
            for (Object item : items) {
                result.add(resolve(map(item)));
            }
        }
        return result;
    }

    private static List<String> successCodes(Map<String, Object> operation) {
        return map(operation.get("responses")).keySet().stream().filter(c -> c.startsWith("2")).toList();
    }

    /** Validation annotations sit on the accessor of a record component, not on the component itself. */
    private static boolean has(RecordComponent c, Class<? extends java.lang.annotation.Annotation> annotation) {
        return c.getAccessor().isAnnotationPresent(annotation);
    }

    private static List<String> problemCodes() {
        return strings(map(map(schema("Problem").get("properties")).get("code")).get("enum"));
    }

    private static Map<String, Object> schema(String name) {
        return map(map(map(spec.get("components")).get("schemas")).get(name));
    }

    /** Follows a local $ref such as #/components/schemas/Currency. */
    private static Map<String, Object> resolve(Map<String, Object> node) {
        Object ref = node.get("$ref");
        if (ref == null) {
            return node;
        }
        Object current = spec;
        for (String part : ((String) ref).substring(2).split("/")) {
            current = map(current).get(part);
        }
        return resolve(map(current));
    }

    private static String schemaRef(Object node) {
        String ref = (String) map(node).get("$ref");
        assertThat(ref).as("a $ref").isNotNull();
        return ref.substring(ref.lastIndexOf('/') + 1);
    }

    private static String schemaNameOf(Class<?> type) {
        return RECORD_SCHEMAS.entrySet().stream().filter(e -> e.getValue() == type).map(Map.Entry::getKey).findFirst()
                .orElseThrow(() -> new AssertionError("no spec schema is mapped to " + type));
    }

    private static List<String> typeNames(Map<String, Object> schema) {
        Object type = schema.get("type");
        if (type instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        return type == null ? List.of() : List.of(String.valueOf(type));
    }

    private void assertJsonType(String what, Type javaType, Map<String, Object> property) {
        List<String> types = typeNames(property).stream().filter(t -> !t.equals("null")).toList();
        String format = (String) property.get("format");
        if (javaType instanceof ParameterizedType list) {
            assertThat(types).as(what).containsExactly("array");
            Type item = list.getActualTypeArguments()[0];
            assertJsonType(what + "[]", item, resolve(map(property.get("items"))));
            return;
        }
        Class<?> c = (Class<?>) javaType;
        if (c == UUID.class) {
            assertThat(types).as(what).containsExactly("string");
            assertThat(format).as(what).isEqualTo("uuid");
        } else if (c == long.class || c == Long.class) {
            assertThat(types).as(what).containsExactly("integer");
            assertThat(format).as(what).isEqualTo("int64");
        } else if (c == int.class || c == Integer.class) {
            assertThat(types).as(what).containsExactly("integer");
            assertThat(format).as(what).isEqualTo("int32");
        } else if (c == boolean.class || c == Boolean.class) {
            assertThat(types).as(what).containsExactly("boolean");
        } else if (c == Instant.class) {
            assertThat(types).as(what).containsExactly("string");
            assertThat(format).as(what).isEqualTo("date-time");
        } else if (c == LocalDate.class) {
            assertThat(types).as(what).containsExactly("string");
            assertThat(format).as(what).isEqualTo("date");
        } else if (c == String.class) {
            assertThat(types).as(what).containsExactly("string");
        } else if (c.isRecord()) {
            assertThat(types).as(what).containsExactly("object");
        } else {
            throw new AssertionError(what + ": no JSON type known for " + c);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object node) {
        return node == null ? Map.of() : (Map<String, Object>) node;
    }

    private static List<String> strings(Object node) {
        if (node == null) {
            return List.of();
        }
        return ((List<?>) node).stream().map(String::valueOf).toList();
    }
}
