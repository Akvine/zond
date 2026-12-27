package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.pair;

import java.util.List;
import java.util.Map;

public final class GrpcExamples {
    private GrpcExamples() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(926, """
                        import java.util.concurrent.TimeUnit;
                        import team.ledger.AccountsGrpc;
                        import io.grpc.Channel;
                        class Ledger {
                            public Object read(Channel channel, Query request) {
                                AccountsGrpc.AccountsBlockingStub stub = AccountsGrpc.newBlockingStub(channel);
                                stub.withDeadlineAfter(300, TimeUnit.MILLISECONDS);
                                return stub.load(request);
                            }
                        }
                        """,
                        "stub.withDeadlineAfter(300, TimeUnit.MILLISECONDS)",
                        "stub = stub.withDeadlineAfter(300, TimeUnit.MILLISECONDS)"),
                change(927, """
                        import java.util.concurrent.TimeUnit;
                        import team.ledger.AccountsGrpc;
                        import io.grpc.Channel;
                        class Ledger {
                            public Object read(Channel channel, Query request) {
                                AccountsGrpc.AccountsBlockingStub stub = AccountsGrpc.newBlockingStub(channel);
                                return stub.withDeadlineAfter(0, TimeUnit.MILLISECONDS).load(request);
                            }
                        }
                        """,
                        "(0,", "(200,"),
                pair(928, """
                        import java.util.concurrent.TimeUnit;
                        import team.ledger.AccountsGrpc;
                        import io.grpc.Channel;
                        class Client {
                            private final AccountsGrpc.AccountsBlockingStub stub;
                            public Client(Channel channel) {
                                this.stub = AccountsGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS);
                            }
                            public Object get(Query query) {
                                return stub.load(query);
                            }
                        }
                        """,
                        """
                        import java.util.concurrent.TimeUnit;
                        import team.ledger.AccountsGrpc;
                        import io.grpc.Channel;
                        class Client {
                            private final AccountsGrpc.AccountsBlockingStub stub;
                            public Client(Channel channel) {
                                this.stub = AccountsGrpc.newBlockingStub(channel);
                            }
                            public Object get(Query query) {
                                return stub.withDeadlineAfter(30, TimeUnit.SECONDS).load(query);
                            }
                        }
                        """),
                change(929, """
                        import java.util.concurrent.TimeUnit;
                        import team.ledger.AccountsGrpc;
                        import io.grpc.Channel;
                        class Ledger {
                            public Object read(Channel channel, Query request) {
                                AccountsGrpc.AccountsBlockingStub stub = AccountsGrpc.newBlockingStub(channel);
                                return stub.load(request);
                            }
                        }
                        """,
                        "stub.load(request)", "stub.withDeadlineAfter(300, TimeUnit.MILLISECONDS).load(request)"),
                change(930, """
                        import io.grpc.stub.StreamObserver;
                        import team.ledger.AccountsGrpc;
                        class Ledger extends AccountsGrpc.AccountsImplBase {
                            public void load(Query request, StreamObserver<Account> response) {
                                if (!request.getActive()) { response.onError(new IllegalStateException()); }
                                response.onCompleted();
                            }
                        }
                        """,
                        "Exception()); }", "Exception()); return; }"),
                new RuleExample(931,
                        Map.of("src/main/java/Ledger.java", """
                        import io.grpc.stub.StreamObserver;
                        import team.ledger.AccountsGrpc;
                        class Ledger extends AccountsGrpc.AccountsImplBase {
                            public void load(Query request, StreamObserver<Account> response) {
                                response.onNext(first());
                                response.onNext(second());
                                response.onCompleted();
                            }
                        }
                        """, "src/main/proto/accounts.proto", """
                        syntax = "proto3";

                        package api.v1;
                        option java_multiple_files = true;
                        option java_package = "team.ledger";

                        message Query { string id = 1; bool active = 2; }
                        message Account { string id = 1; }

                        service Accounts {
                            rpc Load(Query) returns (Account);
                            rpc Watch(Query) returns (stream Account);
                            rpc Upload(stream Query) returns (Account);
                            rpc WatchChanges(stream Query) returns (stream Account);
                        }

                        """),
                        Map.of("src/main/java/Ledger.java", """
                        import io.grpc.stub.StreamObserver;
                        import team.ledger.AccountsGrpc;
                        class Ledger extends AccountsGrpc.AccountsImplBase {
                            public void load(Query request, StreamObserver<Account> response) {
                                response.onNext(first());
                                response.onCompleted();
                            }
                        }
                        """, "src/main/proto/accounts.proto", """
                        syntax = "proto3";

                        package api.v1;
                        option java_multiple_files = true;
                        option java_package = "team.ledger";

                        message Query { string id = 1; bool active = 2; }
                        message Account { string id = 1; }

                        service Accounts {
                            rpc Load(Query) returns (Account);
                            rpc Watch(Query) returns (stream Account);
                            rpc Upload(stream Query) returns (Account);
                            rpc WatchChanges(stream Query) returns (stream Account);
                        }

                        """)),
                new RuleExample(932,
                        Map.of("src/main/java/Ledger.java", """
                        import io.grpc.stub.StreamObserver;
                        import team.ledger.AccountsGrpc;
                        class Ledger extends AccountsGrpc.AccountsImplBase {
                            public void load(Query request, StreamObserver<Account> response) {
                                response.onNext(first());
                            }
                        }
                        """, "src/main/proto/accounts.proto", """
                        syntax = "proto3";

                        package api.v1;
                        option java_multiple_files = true;
                        option java_package = "team.ledger";

                        message Query { string id = 1; bool active = 2; }
                        message Account { string id = 1; }

                        service Accounts {
                            rpc Load(Query) returns (Account);
                            rpc Watch(Query) returns (stream Account);
                            rpc Upload(stream Query) returns (Account);
                            rpc WatchChanges(stream Query) returns (stream Account);
                        }

                        """),
                        Map.of("src/main/java/Ledger.java", """
                        import io.grpc.stub.StreamObserver;
                        import team.ledger.AccountsGrpc;
                        class Ledger extends AccountsGrpc.AccountsImplBase {
                            public void load(Query request, StreamObserver<Account> response) {
                                response.onNext(first());
                                response.onCompleted();
                            }
                        }
                        """, "src/main/proto/accounts.proto", """
                        syntax = "proto3";

                        package api.v1;
                        option java_multiple_files = true;
                        option java_package = "team.ledger";

                        message Query { string id = 1; bool active = 2; }
                        message Account { string id = 1; }

                        service Accounts {
                            rpc Load(Query) returns (Account);
                            rpc Watch(Query) returns (stream Account);
                            rpc Upload(stream Query) returns (Account);
                            rpc WatchChanges(stream Query) returns (stream Account);
                        }

                        """)));
    }
}
