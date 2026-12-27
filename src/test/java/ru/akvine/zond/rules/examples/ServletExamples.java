package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class ServletExamples {
    private ServletExamples() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(888, """
                        import jakarta.servlet.http.*;
                        class Endpoint {
                            public void handle(HttpServletRequest request, HttpServletResponse response) throws Exception {
                                response.getWriter();
                                response.getOutputStream();
                            }
                        }
                        """,
                        "response.getOutputStream();",
                        """
                        response.reset();
                                response.getOutputStream();
                        """),
                change(889, """
                        import jakarta.servlet.http.*;
                        class Endpoint {
                            public void handle(HttpServletRequest request, HttpServletResponse response) throws Exception {
                                request.getReader();
                                request.getInputStream();
                            }
                        }
                        """,
                        "getInputStream()", "getReader()"),
                change(890, """
                        import jakarta.servlet.http.*;
                        class Endpoint {
                            public void handle(HttpServletRequest request, HttpServletResponse response) throws Exception {
                                response.getWriter();
                                response.setCharacterEncoding("UTF-8");
                            }
                        }
                        """,
                        """
                        response.getWriter();
                                response.setCharacterEncoding("UTF-8");
                        """,
                        """
                        response.setCharacterEncoding("UTF-8");
                                response.getWriter();
                        """),
                change(891, """
                        import jakarta.servlet.http.*;
                        class Endpoint {
                            public void handle(HttpServletRequest request, HttpServletResponse response) throws Exception {
                                response.flushBuffer();
                                response.sendError(404);
                            }
                        }
                        """,
                        "response.flushBuffer();", "response.resetBuffer();"),
                change(892, """
                        import jakarta.servlet.http.*;
                        class Endpoint {
                            public void handle(HttpServletRequest request, HttpServletResponse response) throws Exception {
                                response.sendError(403);
                                response.setHeader("X-Detail", "denied");
                            }
                        }
                        """,
                        "response.sendError(403);", "response.setStatus(403);"),
                change(893, """
                        import jakarta.servlet.http.*;
                        class Endpoint {
                            public void handle(HttpServletRequest request, HttpServletResponse response) throws Exception {
                                response.getWriter().write("ok");
                                response.setBufferSize(8192);
                            }
                        }
                        """,
                        "response.getWriter().write(\"ok\");", "response.getWriter();"),
                change(894, """
                        import jakarta.servlet.http.*;
                        class Endpoint {
                            public void handle(HttpServletRequest request, HttpServletResponse response) throws Exception {
                                response.sendRedirect("/next");
                                response.getWriter().println("continue");
                            }
                        }
                        """,
                        "response.sendRedirect(\"/next\");", "response.setStatus(200);"));
    }
}
