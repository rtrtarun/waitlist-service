package com.assessment.waitlist.http;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.model.SimpleRequest;
import com.atlassian.oai.validator.model.SimpleResponse;
import com.atlassian.oai.validator.report.MessageResolver;
import com.atlassian.oai.validator.report.ValidationReport;
import com.atlassian.oai.validator.schema.SchemaValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Test helper: validates HTTP exchanges against the published OpenAPI file (test-strategy 6.5).
 * Every HTTP test exchange passes through {@link #assertConforms}; nothing else duplicates this logic.
 * Public so that the end-to-end client in the {@code e2e} package uses the same choke point (test-strategy 6.7).
 */
public final class OpenApiContract {
    static final String SPEC_RESOURCE = "/openapi/openapi.yaml";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SPEC = loadSpec();
    private static final OpenApiInteractionValidator VALIDATOR =
            OpenApiInteractionValidator.createForInlineApiSpecification(SPEC).build();

    private OpenApiContract() {
    }

    private static String loadSpec() {
        try (InputStream in = OpenApiContract.class.getResourceAsStream(SPEC_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("Classpath resource missing: " + SPEC_RESOURCE);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + SPEC_RESOURCE, e);
        }
    }

    public static String specText() {
        return SPEC;
    }

    /** Validates one exchange. {@code pathAndQuery} is the raw request target, e.g. {@code /v1/learners/a?completedCourses=X}. */
    static ValidationReport validate(String method, String pathAndQuery, int status, String contentType, String body,
                                     Map<String, String> responseHeaders) {
        int q = pathAndQuery.indexOf('?');
        String path = q < 0 ? pathAndQuery : pathAndQuery.substring(0, q);
        SimpleRequest.Builder req = new SimpleRequest.Builder(method, path);
        if (q >= 0) {
            for (String pair : pathAndQuery.substring(q + 1).split("&")) {
                int eq = pair.indexOf('=');
                String name = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
                String value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                req.withQueryParam(name, value);
            }
        }
        SimpleResponse.Builder res = SimpleResponse.Builder.status(status);
        if (contentType != null) {
            res.withContentType(contentType);
        }
        if (body != null && !body.isEmpty()) {
            res.withBody(body);
        }
        responseHeaders.forEach(res::withHeader);
        return VALIDATOR.validate(req.build(), res.build());
    }

    /** A response header map for exchanges that are built by hand: a conforming X-Request-Id. */
    static final Map<String, String> WITH_REQUEST_ID = Map.of("X-Request-Id", "test-request-id");

    /**
     * The headers of a real response, for the validator. Names are canonicalised for the headers the contract
     * declares, because {@code java.net.http} lower-cases them.
     */
    public static Map<String, String> headers(java.net.http.HttpResponse<?> res) {
        Map<String, String> out = new java.util.HashMap<>();
        res.headers().map().forEach((name, values) -> {
            if (!values.isEmpty()) {
                out.put(canonical(name), values.get(0));
            }
        });
        return out;
    }

    private static String canonical(String name) {
        return switch (name.toLowerCase(java.util.Locale.ROOT)) {
            case "x-request-id" -> "X-Request-Id";
            case "www-authenticate" -> "WWW-Authenticate";
            case "allow" -> "Allow";
            default -> name;
        };
    }

    /**
     * The one assertion for HTTP exchanges: fails with the validator's report unless the exchange conforms. The
     * response headers are validated too, so a missing X-Request-Id fails (it is declared required).
     */
    public static void assertConforms(String method, String pathAndQuery, int status, String contentType, String body,
                                      Map<String, String> responseHeaders) {
        ValidationReport report = validate(method, pathAndQuery, status, contentType, body, responseHeaders);
        if (report.hasErrors()) {
            throw new AssertionError("Contract violation for " + method + " " + pathAndQuery + " -> " + status
                    + "\n" + describe(report) + "\nbody: " + body);
        }
    }

    /**
     * For requests that are deliberately invalid by the spec itself (a blank or empty {@code learnerId}), which the
     * contract documents as a 400: the request cannot match the operation, so only the response is validated,
     * against the named operation ({@code pathTemplate} such as {@code /v1/offering/enrollments/{learnerId}}).
     */
    static void assertInvalidRequestResponseConforms(String method, String pathTemplate, int status,
                                                     String contentType, String body,
                                                     Map<String, String> responseHeaders) {
        SimpleResponse.Builder res = SimpleResponse.Builder.status(status);
        responseHeaders.forEach(res::withHeader);
        if (contentType != null) {
            res.withContentType(contentType);
        }
        if (body != null && !body.isEmpty()) {
            res.withBody(body);
        }
        ValidationReport report = VALIDATOR.validateResponse(pathTemplate,
                com.atlassian.oai.validator.model.Request.Method.valueOf(method), res.build());
        if (report.hasErrors()) {
            throw new AssertionError("Contract violation for " + method + " " + pathTemplate + " -> " + status
                    + "\n" + describe(report) + "\nbody: " + body);
        }
    }

    /**
     * For routing failures the contract deliberately does not document (unknown path, unsupported method):
     * the exchange must be reported as undocumented with exactly this validator message key.
     */
    static void assertUndocumented(String expectedKey, String method, String pathAndQuery, int status,
                                   String contentType, String body, Map<String, String> responseHeaders) {
        ValidationReport report = validate(method, pathAndQuery, status, contentType, body, responseHeaders);
        Set<String> keys = report.getMessages().stream().map(ValidationReport.Message::getKey)
                .collect(Collectors.toCollection(TreeSet::new));
        if (!keys.contains(expectedKey)) {
            throw new AssertionError("Expected '" + expectedKey + "' for " + method + " " + pathAndQuery
                    + " but got " + keys);
        }
    }

    static String describe(ValidationReport report) {
        return report.getMessages().stream()
                .map(m -> m.getLevel() + " " + m.getKey() + ": " + m.getMessage())
                .collect(Collectors.joining("\n"));
    }

    // ---- Spec-level checks ----

    static SwaggerParseResult parse(String yaml) {
        ParseOptions options = new ParseOptions();
        options.setResolve(true);
        return new OpenAPIV3Parser().readContents(yaml, null, options);
    }

    /** Parse errors of the published file (empty when valid). */
    static List<String> specErrors() {
        SwaggerParseResult result = parse(SPEC);
        List<String> errors = new ArrayList<>(result.getMessages() == null ? List.of() : result.getMessages());
        if (result.getOpenAPI() == null) {
            errors.add("no OpenAPI model produced");
        }
        return errors;
    }

    /** Every documented (method, path template, status) as {@code "METHOD /path STATUS"}. */
    static Set<String> documentedTriples() {
        OpenAPI api = parse(SPEC).getOpenAPI();
        Set<String> triples = new TreeSet<>();
        for (Map.Entry<String, PathItem> path : api.getPaths().entrySet()) {
            for (Map.Entry<PathItem.HttpMethod, Operation> op : path.getValue().readOperationsMap().entrySet()) {
                for (String status : op.getValue().getResponses().keySet()) {
                    triples.add(op.getKey() + " " + path.getKey() + " " + status);
                }
            }
        }
        return triples;
    }

    /** Every {@code example} in the file that does not validate against its own schema (empty when all do). */
    static List<String> exampleViolations(String yaml) {
        OpenAPI api = parse(yaml).getOpenAPI();
        SchemaValidator validator = new SchemaValidator(api, new MessageResolver());
        List<String> violations = new ArrayList<>();
        Map<Schema<?>, Boolean> seen = new IdentityHashMap<>();
        if (api.getComponents() != null) {
            if (api.getComponents().getSchemas() != null) {
                api.getComponents().getSchemas().forEach((n, s) -> walk("schema " + n, s, validator, violations, seen));
            }
            if (api.getComponents().getParameters() != null) {
                api.getComponents().getParameters()
                        .forEach((n, p) -> walk("parameter " + n, p.getSchema(), validator, violations, seen));
            }
        }
        for (Map.Entry<String, PathItem> path : api.getPaths().entrySet()) {
            List<Parameter> params = new ArrayList<>();
            if (path.getValue().getParameters() != null) {
                params.addAll(path.getValue().getParameters());
            }
            path.getValue().readOperations().forEach(op -> {
                if (op.getParameters() != null) {
                    params.addAll(op.getParameters());
                }
            });
            params.forEach(p -> walk(path.getKey() + " parameter " + p.getName(), p.getSchema(), validator, violations, seen));
        }
        return violations;
    }

    private static void walk(String where, Schema<?> schema, SchemaValidator validator, List<String> out,
                             Map<Schema<?>, Boolean> seen) {
        if (schema == null || seen.put(schema, Boolean.TRUE) != null) {
            return;
        }
        if (schema.getExample() != null) {
            try {
                ValidationReport report = validator.validate(JSON.writeValueAsString(schema.getExample()), schema, "example");
                if (report.hasErrors()) {
                    out.add(where + ": " + describe(report));
                }
            } catch (IOException e) {
                out.add(where + ": example not serialisable: " + e.getMessage());
            }
        }
        if (schema.getProperties() != null) {
            schema.getProperties().forEach((n, s) -> walk(where + "." + n, s, validator, out, seen));
        }
        if (schema.getItems() != null) {
            walk(where + "[]", schema.getItems(), validator, out, seen);
        }
    }
}
