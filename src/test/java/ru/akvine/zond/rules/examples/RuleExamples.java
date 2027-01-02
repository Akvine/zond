package ru.akvine.zond.rules.examples;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** Общий реестр пар для проверок JUnit и справочника с примерами. */
public final class RuleExamples {
    private RuleExamples() {
    }

    public static List<RuleExample> all() {
        return Stream.of(
                JavaFoundations.cases(),
                ConcurrencyAndServices.cases(),
                PersistenceAndBoundaries.cases(),
                JavaAndSpringContracts.cases(),
                PersistenceAndConcurrency.cases(),
                ApplicationContracts.cases(),
                RuntimeAndWeb.cases(),
                JavaAndQuerySemantics.cases(),
                DeploymentAndSettings.cases(),
                DataFlowAndMappings.cases(),
                MessagingAndServices.cases(),
                JmixAndResources.cases(),
                ServicesAndCollections.cases(),
                TransactionsAndFunctions.cases(),
                CollectionsAndDatabaseCost.cases(),
                ApplicationReliability.cases(),
                DeploymentAndPersistence.cases(),
                WorkersEventsAndCaches.cases(),
                MoneyStreamsAndCapacity.cases(),
                EnterpriseProtocols.cases(),
                JavaTypesAndStyle.cases(),
                SqlAndRepeatedWork.cases(),
                CacheAndTransactions.cases(),
                ConfigurationContracts.cases(),
                KafkaContracts.cases(),
                StreamContracts.cases(),
                ExecutorContracts.cases(),
                TimeContracts.cases(),
                DecimalContracts.cases(),
                HibernateContracts.cases(),
                JdbcCursorContracts.cases(),
                SqlRelationalContracts.cases(),
                SqlWriteContracts.cases(),
                EmptyValueContracts.cases(),
                MemoryContracts.cases(),
                AlgorithmContracts.cases(),
                QueueContracts.cases(),
                UnicodeContracts.cases(),
                HttpResponses.cases(),
                ServletExamples.cases(),
                RetryExamples.cases(),
                ReactiveRetryContracts.cases(),
                HedgedRequests.cases(),
                RabbitDeliveriesExamples.cases(),
                KafkaRecoveryExamples.cases(),
                ProtocolContracts.cases(),
                RetryInterceptorsExamples.cases(),
                GrpcExamples.cases(),
                ModularApplications.cases(),
                MicrometerContracts.cases(),
                RouteContracts.cases(),
                OpenApiContracts.cases(),
                HttpClientContracts.cases(),
                TomcatContracts.cases(),
                KubernetesContracts.cases(),
                ActuatorContracts.cases(),
                MavenContracts.cases(),
                DockerContracts.cases(),
                ComposeContracts.cases(),
                KubeWorkloadContracts.cases(),
                JavaPlatformContracts.cases(),
                JavaModuleContracts.cases(),
                MongoContracts.cases(),
                CassandraContracts.cases(),
                UuidContracts.cases(),
                IteratorContracts.cases(),
                JupiterContracts.cases(),
                MockitoContracts.cases(),
                SpringEventContracts.cases(),
                SpringTestContracts.cases(),
                DistributedStoreContracts.cases(),
                JdbcMigrationContracts.cases(),
                PrivacyContracts.cases(),
                RepositoryContracts.cases(),
                IdentifierExamples.cases(),
                JavaApiExamples.cases(),
                StreamSelectionExamples.cases(),
                PagingExamples.cases(),
                TimeCostExamples.cases(),
                DataCostExamples.cases(),
                ValidationGroupExamples.cases())
                .flatMap(List::stream)
                .sorted(Comparator.comparingInt(RuleExample::number))
                .toList();
    }
}
