package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.Set;

/** Числовые литералы, константы Spring и Servlet, включая статические импорты и локальные псевдонимы. */
public final class ResponseCodes {
    private static final String STATUS = "org.springframework.http.HttpStatus";
    private static final String CODE = "org.springframework.http.HttpStatusCode";
    private static final Set<String> SERVLETS = Set.of("javax.servlet.http.HttpServletResponse",
            "jakarta.servlet.http.HttpServletResponse");

    private ResponseCodes() {
    }

    public static Integer of(Expression status) {
        return resolve(status, 0);
    }

    private static Integer resolve(Expression status, int depth) {
        if (depth >= 8) {
            return null;
        }
        Expression value = LocalTypes.initialExpression(status);
        Long literal = ConstantOperations.number(value);
        if (literal != null && literal >= Integer.MIN_VALUE && literal <= Integer.MAX_VALUE) {
            return literal.intValue();
        }
        if (value instanceof MethodCallExpr call) {
            if (call.getArguments().size() == 1 && call.getNameAsString().equals("valueOf")
                    && (LibrarySymbols.qualified(call, CODE) || LibrarySymbols.qualified(call, STATUS))) {
                return resolve(call.getArgument(0), depth + 1);
            }
            if (call.getArguments().isEmpty() && call.getNameAsString().equals("value") && call.getScope().isPresent()) {
                return resolve(call.getScope().get(), depth + 1);
            }
        }
        if (value.isNameExpr() || value.isFieldAccessExpr()) {
            String name = LibrarySymbols.constantName(value);
            if (LibrarySymbols.constantOwner(value, STATUS)) {
                return named(name);
            }
            if (name.startsWith("SC_") && SERVLETS.stream().anyMatch(owner -> LibrarySymbols.constantOwner(value, owner))) {
                return named(name.substring(3));
            }
            if (LocalTypes.findDeclaration(value).orElse(null) instanceof VariableDeclarator variable
                    && variable.getInitializer().isPresent() && !ConstantValues.isReassigned(variable)
                    && variable.getParentNode().filter(parent -> parent instanceof FieldDeclaration field
                    && field.isFinal()).isPresent()) {
                return resolve(variable.getInitializer().get(), depth + 1);
            }
        }
        return null;
    }

    private static Integer named(String name) {
        return switch (name) {
            case "CONTINUE" -> 100;
            case "SWITCHING_PROTOCOLS" -> 101;
            case "PROCESSING" -> 102;
            case "CHECKPOINT", "EARLY_HINTS" -> 103;
            case "OK" -> 200;
            case "CREATED" -> 201;
            case "ACCEPTED" -> 202;
            case "NON_AUTHORITATIVE_INFORMATION" -> 203;
            case "NO_CONTENT" -> 204;
            case "RESET_CONTENT" -> 205;
            case "PARTIAL_CONTENT" -> 206;
            case "MULTI_STATUS" -> 207;
            case "ALREADY_REPORTED" -> 208;
            case "IM_USED" -> 226;
            case "MULTIPLE_CHOICES" -> 300;
            case "MOVED_PERMANENTLY" -> 301;
            case "MOVED_TEMPORARILY", "FOUND" -> 302;
            case "SEE_OTHER" -> 303;
            case "NOT_MODIFIED" -> 304;
            case "USE_PROXY" -> 305;
            case "TEMPORARY_REDIRECT" -> 307;
            case "PERMANENT_REDIRECT" -> 308;
            case "BAD_REQUEST" -> 400;
            case "UNAUTHORIZED" -> 401;
            case "PAYMENT_REQUIRED" -> 402;
            case "FORBIDDEN" -> 403;
            case "NOT_FOUND" -> 404;
            case "METHOD_NOT_ALLOWED" -> 405;
            case "NOT_ACCEPTABLE" -> 406;
            case "PROXY_AUTHENTICATION_REQUIRED" -> 407;
            case "REQUEST_TIMEOUT" -> 408;
            case "CONFLICT" -> 409;
            case "GONE" -> 410;
            case "LENGTH_REQUIRED" -> 411;
            case "PRECONDITION_FAILED" -> 412;
            case "PAYLOAD_TOO_LARGE", "REQUEST_ENTITY_TOO_LARGE", "CONTENT_TOO_LARGE" -> 413;
            case "REQUEST_URI_TOO_LONG", "URI_TOO_LONG" -> 414;
            case "UNSUPPORTED_MEDIA_TYPE" -> 415;
            case "REQUESTED_RANGE_NOT_SATISFIABLE", "RANGE_NOT_SATISFIABLE" -> 416;
            case "EXPECTATION_FAILED" -> 417;
            case "I_AM_A_TEAPOT" -> 418;
            case "MISDIRECTED_REQUEST" -> 421;
            case "UNPROCESSABLE_ENTITY", "UNPROCESSABLE_CONTENT" -> 422;
            case "LOCKED" -> 423;
            case "FAILED_DEPENDENCY" -> 424;
            case "TOO_EARLY" -> 425;
            case "UPGRADE_REQUIRED" -> 426;
            case "PRECONDITION_REQUIRED" -> 428;
            case "TOO_MANY_REQUESTS" -> 429;
            case "REQUEST_HEADER_FIELDS_TOO_LARGE" -> 431;
            case "UNAVAILABLE_FOR_LEGAL_REASONS" -> 451;
            case "INTERNAL_SERVER_ERROR" -> 500;
            case "NOT_IMPLEMENTED" -> 501;
            case "BAD_GATEWAY" -> 502;
            case "SERVICE_UNAVAILABLE" -> 503;
            case "GATEWAY_TIMEOUT" -> 504;
            case "HTTP_VERSION_NOT_SUPPORTED" -> 505;
            case "VARIANT_ALSO_NEGOTIATES" -> 506;
            case "INSUFFICIENT_STORAGE" -> 507;
            case "LOOP_DETECTED" -> 508;
            case "BANDWIDTH_LIMIT_EXCEEDED" -> 509;
            case "NOT_EXTENDED" -> 510;
            case "NETWORK_AUTHENTICATION_REQUIRED" -> 511;
            default -> null;
        };
    }
}
