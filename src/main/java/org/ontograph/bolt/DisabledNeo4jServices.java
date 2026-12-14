package org.ontograph.bolt;

import org.neo4j.dbms.api.DatabaseManagementService;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.config.Configuration;
import org.neo4j.graphdb.event.*;
import org.neo4j.ssl.config.*;
import org.neo4j.configuration.ssl.SslPolicyScope;
import org.neo4j.ssl.SslPolicy;
import org.neo4j.server.config.AuthConfigProvider;
import org.neo4j.server.rest.repr.MappingRepresentation;

import java.util.List;

/**
 * 禁用 Neo4j 数据存储、发现和独立认证发现端点；意外调用立即失败，不使用测试替身。
 */
final class DisabledNeo4jServices implements DatabaseManagementService, SslPolicyProvider, AuthConfigProvider {
    private UnsupportedOperationException disabled() {
        return new UnsupportedOperationException("当前服务只使用 Doris，不启用 Neo4j 数据库、发现或 TLS 策略管理");
    }

    @Override
    public GraphDatabaseService database(String name) {
        throw disabled();
    }

    @Override
    public void createDatabase(String name, Configuration config) {
        throw disabled();
    }

    @Override
    public void dropDatabase(String name) {
        throw disabled();
    }

    @Override
    public void startDatabase(String name) {
        throw disabled();
    }

    @Override
    public void shutdownDatabase(String name) {
        throw disabled();
    }

    @Override
    public List<String> listDatabases() {
        throw disabled();
    }

    @Override
    public void registerDatabaseEventListener(DatabaseEventListener listener) {
        throw disabled();
    }

    @Override
    public void unregisterDatabaseEventListener(DatabaseEventListener listener) {
        throw disabled();
    }

    @Override
    public void registerTransactionEventListener(String name, TransactionEventListener<?> listener) {
        throw disabled();
    }

    @Override
    public void unregisterTransactionEventListener(String name, TransactionEventListener<?> listener) {
        throw disabled();
    }

    @Override
    public void shutdown() {
        throw disabled();
    }

    @Override
    public boolean hasPolicyForScope(SslPolicyScope scope) {
        return false;
    }

    @Override
    public SslPolicy getPolicy(SslPolicyScope scope) {
        throw disabled();
    }

    @Override
    public void addPolicyChangeListener(SslPolicyChangeListener listener) {
        throw disabled();
    }

    @Override
    public void removePolicyChangeListener(SslPolicyChangeListener listener) {
        throw disabled();
    }

    @Override
    public void reloadPolicies() {
        throw disabled();
    }

    @Override
    public void reloadPoliciesOnFileChange() {
        throw disabled();
    }

    @Override
    public MappingRepresentation getRepresentation() {
        throw disabled();
    }
}
