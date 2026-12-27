package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.CommittedServletOperationRule;
import ru.akvine.zond.rules.logical.ConflictingServletInputRule;
import ru.akvine.zond.rules.logical.ConflictingServletOutputRule;
import ru.akvine.zond.rules.logical.DiscardedServletOutputRule;
import ru.akvine.zond.rules.logical.ForbiddenResponseBodyRule;
import ru.akvine.zond.rules.logical.ForbiddenResponseLengthRule;
import ru.akvine.zond.rules.logical.IgnoredServletHeadersRule;
import ru.akvine.zond.rules.logical.IncorrectContentLengthRule;
import ru.akvine.zond.rules.logical.InvalidHttpStatusRule;
import ru.akvine.zond.rules.logical.InvalidRetryAfterRule;
import ru.akvine.zond.rules.logical.LateServletBufferSizeRule;
import ru.akvine.zond.rules.logical.LateServletEncodingRule;

import static org.assertj.core.api.Assertions.assertThat;

public class ServletContractPrecisionTest {
    private static String servlet(String body) {
        return """
                import java.io.*;
                import java.util.concurrent.Callable;
                import jakarta.servlet.*;
                import jakarta.servlet.http.*;
                class Endpoint {
                    public void handle(HttpServletRequest request, HttpServletResponse response,
                                       HttpServletResponse another, boolean valid) throws Exception {
                        %s
                    }
                }
                """.formatted(body);
    }

    @ParameterizedTest
    @ValueSource(strings = {"jakarta.servlet", "javax.servlet"})
    public void distinguishesResetFromResetBufferAndUnrelatedReceivers(String namespace) {
        ConflictingServletOutputRule rule = new ConflictingServletOutputRule();
        String code = servlet("""
                ServletResponse alias = response;
                response.getOutputStream();
                alias.resetBuffer();
                alias.getWriter();
                """).replace("jakarta.servlet", namespace);
        assertThat(RuleTests.lines(rule, code)).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("resetBuffer()", "reset()"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("alias.getWriter()", "another.getWriter()"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("alias.getWriter()", "alias.getOutputStream()"))).isEmpty();
    }

    @Test
    public void distinguishesConditionalReadsAndLocalAliases() {
        ConflictingServletInputRule rule = new ConflictingServletInputRule();
        String code = servlet("""
                ServletRequest copy = request;
                if (valid) {
                    copy.getReader();
                }
                if (!valid) {
                    request.getInputStream();
                }
                """);
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("if (!valid)", "if (valid)"))).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("if (!valid)", "if (valid)").replace("copy.getReader();", "copy.getReader(); return;"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"getReader()", "getParameter(\"lang\")", "getParameterMap()", "getParameterNames()"})
    public void requestEncodingMustPrecedeParsing(String read) {
        LateServletEncodingRule rule = new LateServletEncodingRule();
        String access = "request." + read + ";";
        String encoding = "request.setCharacterEncoding(\"UTF-8\");";
        assertThat(RuleTests.lines(rule, servlet(access + encoding))).hasSize(1);
        assertThat(RuleTests.lines(rule, servlet(encoding + access))).isEmpty();
        assertThat(RuleTests.lines(rule, servlet(encoding + access + encoding))).isEmpty();
    }

    @Test
    public void lateEncodingAndBufferAllocationDependOnDifferentOperations() {
        LateServletBufferSizeRule buffer = new LateServletBufferSizeRule();
        LateServletEncodingRule encoding = new LateServletEncodingRule();
        String code = servlet("""
                PrintWriter writer = response.getWriter();
                response.setCharacterEncoding("UTF-8");
                writer.println("ok");
                response.setBufferSize(4096);
                """);
        assertThat(RuleTests.lines(buffer, code)).hasSize(1);
        assertThat(RuleTests.lines(encoding, code)).hasSize(1);
        assertThat(RuleTests.lines(buffer, code.replace("writer.println(\"ok\");", ""))).isEmpty();
        assertThat(RuleTests.lines(encoding, code.replace("PrintWriter writer = response.getWriter();", ""))).isEmpty();
        assertThat(RuleTests.lines(buffer, servlet("response.getWriter().write(\"\");response.setBufferSize(8192);"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"response.flushBuffer();", "response.getOutputStream().flush();",
            "response.getWriter().close();", "response.sendError(401);", "response.sendRedirect(\"/login\");"})
    public void recognizesCommitAndTheGuardForAnUncommittedResponse(String commit) {
        CommittedServletOperationRule rule = new CommittedServletOperationRule();
        assertThat(RuleTests.lines(rule, servlet(commit + "response.reset();"))).hasSize(1);
        assertThat(RuleTests.lines(rule, servlet(commit + "if (!response.isCommitted()) { response.reset(); }"))).isEmpty();
        assertThat(RuleTests.lines(rule, servlet(commit + "if (response.isCommitted()) { return; } response.reset();"))).isEmpty();
        assertThat(RuleTests.lines(rule, servlet(commit + "another.sendError(401);"))).isEmpty();
    }

    @Test
    public void includesTryWithResourcesAndForward() {
        String code = servlet("""
                try (PrintWriter output = response.getWriter()) {
                    response.setStatus(202);
                    output.write("ok");
                }
                response.setHeader("X-Name", "new");
                request.getRequestDispatcher("/other").forward(request, response);
                """);
        assertThat(RuleTests.lines(new IgnoredServletHeadersRule(), code)).hasSize(1);
        assertThat(RuleTests.lines(new CommittedServletOperationRule(), code)).hasSize(1);
    }

    @Test
    public void closingTheHeadersStillAllowsSendingTheBody() {
        DiscardedServletOutputRule rule = new DiscardedServletOutputRule();
        String code = servlet("""
                response.sendRedirect("/complete");
                PrintWriter out = response.getWriter();
                out.print(1);
                """);
        assertThat(RuleTests.lines(rule, code)).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("sendRedirect(\"/complete\")", "flushBuffer()"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("sendRedirect(\"/complete\")", "setStatus(202)"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("sendRedirect(\"/complete\")", "sendError(403)"))).hasSize(1);
    }

    @Test
    public void checksStatusAndKnownLengthsAtTheEndOfThePath() {
        String code = servlet("""
                response.setStatus(HttpServletResponse.SC_NO_CONTENT);
                response.setContentLength(1);
                response.getOutputStream().write(65);
                """);
        assertThat(RuleTests.lines(new ForbiddenResponseBodyRule(), code)).hasSize(1);
        assertThat(RuleTests.lines(new ForbiddenResponseLengthRule(), code)).hasSize(1);
        assertThat(RuleTests.lines(new IncorrectContentLengthRule(), code)).isEmpty();
        String reset = code.replace("response.getOutputStream()", "response.reset(); response.getOutputStream()");
        assertThat(RuleTests.lines(new ForbiddenResponseBodyRule(), reset)).isEmpty();
        assertThat(RuleTests.lines(new ForbiddenResponseLengthRule(), reset)).isEmpty();
        assertThat(RuleTests.lines(new InvalidHttpStatusRule(), code.replace("HttpServletResponse.SC_NO_CONTENT", "700"))).hasSize(1);
        assertThat(RuleTests.lines(new IncorrectContentLengthRule(), code.replace("write(65)", "write(new byte[5])"))).hasSize(1);
        assertThat(RuleTests.lines(new InvalidRetryAfterRule(), servlet("response.setHeader(\"Retry-After\", \"1m\");"))).hasSize(1);
    }

    @Test
    public void skipsImportsAndDeferredCallbacksOfOtherObjects() {
        String code = servlet("""
                response.getWriter();
                response.getOutputStream();
                """);
        assertThat(RuleTests.lines(new ConflictingServletOutputRule(),
                code.replace("import jakarta.servlet.http.*;", "import app.HttpServletResponse;"))).isEmpty();
        assertThat(RuleTests.lines(new ConflictingServletOutputRule(), servlet("""
                Callable<String> callback = () -> {
                    response.getWriter();
                    return "ok";
                };
                response.getOutputStream();
                """))).isEmpty();
    }

    @Test
    public void followsStandardWrappersAndTheSelectedReceiver() {
        ConflictingServletOutputRule output = new ConflictingServletOutputRule();
        String code = servlet("""
                HttpServletResponse selected = valid ? response : another;
                ServletResponse wrapper = new ServletResponseWrapper(new HttpServletResponseWrapper(selected));
                wrapper.getOutputStream();
                if (valid) {
                    response.getWriter();
                }
                """);
        assertThat(RuleTests.lines(output, code)).hasSize(1);
        assertThat(RuleTests.lines(output, code.replace("if (valid)", "if (!valid)"))).isEmpty();
        assertThat(RuleTests.lines(output, code.replace("HttpServletResponseWrapper(selected)", "HttpServletResponseWrapper(another)"))).isEmpty();
        String input = servlet("""
                HttpServletRequest proxy = new HttpServletRequestWrapper(request);
                proxy.getInputStream();
                request.getReader();
                """);
        assertThat(RuleTests.lines(new ConflictingServletInputRule(), input)).hasSize(1);
    }

    @Test
    public void closingAnExistingStreamCommitsItsOriginalReceiver() {
        CommittedServletOperationRule rule = new CommittedServletOperationRule();
        String code = servlet("""
                HttpServletResponseWrapper proxy = new HttpServletResponseWrapper(response);
                OutputStream channel = proxy.getOutputStream();
                proxy.setResponse(another);
                try (channel) {
                    channel.write(1);
                }
                response.reset();
                """);
        assertThat(RuleTests.lines(rule, code)).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("response.reset()", "another.reset()"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("try (channel)", "try (Closeable closer = channel)"))).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("try (channel)", "if (false)"))).isEmpty();
    }

    @Test
    public void doesNotAssumeCustomResponseWrappersDelegateAllOperations() {
        String code = servlet("""
                HttpServletResponseWrapper wrapper = new HttpServletResponseWrapper(response) {
                    @Override
                    public PrintWriter getWriter() {
                        return new PrintWriter(new StringWriter());
                    }
                };
                wrapper.getWriter();
                response.getOutputStream();
                """);
        assertThat(RuleTests.lines(new ConflictingServletOutputRule(), code)).isEmpty();
    }

    @Test
    public void reportsTheHeaderThatIsWrongAndHonorsReplacement() {
        InvalidRetryAfterRule retry = new InvalidRetryAfterRule();
        String code = servlet("""
                response.setHeader("Retry-After", "tomorrow");
                response.setHeader("X-Ref", "batch");
                """);
        assertThat(RuleTests.lines(retry, code)).containsExactly(8);
        assertThat(RuleTests.lines(retry, code.replace("X-Ref\", \"batch", "Retry-After\", \"25"))).isEmpty();
        assertThat(RuleTests.lines(retry, code.replace("setHeader(\"Retry-After\", \"tomorrow\")",
                "setDateHeader(\"Retry-After\", -1L)"))).isEmpty();
    }
}
