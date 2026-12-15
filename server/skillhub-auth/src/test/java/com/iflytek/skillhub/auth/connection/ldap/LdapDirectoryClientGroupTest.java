package com.iflytek.skillhub.auth.connection.ldap;

import static com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryException.Reason.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.listener.InMemoryListenerConfig;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import com.unboundid.ldap.sdk.Attribute;
import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.Entry;
import com.unboundid.ldap.sdk.OperationType;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.util.ssl.KeyStoreKeyManager;
import com.unboundid.util.ssl.SSLUtil;
import com.unboundid.util.ssl.TrustStoreTrustManager;
import com.unboundid.util.ssl.cert.ManageCertificates;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocketFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LdapDirectoryClientGroupTest {
    private static final String AUTHORITY = "corp";
    private static final String ROOT_DN = "dc=example,dc=org";
    private static final String ACCOUNTS_DN = "cn=accounts," + ROOT_DN;
    private static final String USERS_DN = "cn=users," + ACCOUNTS_DN;
    private static final String GROUPS_DN = "cn=groups," + ACCOUNTS_DN;
    private static final String BIND_DN = "cn=reader," + ROOT_DN;
    private static final String USER_DN = "uid=alice," + USERS_DN;
    private static final String REVIEWER_GROUP_DN = "cn=reviewers," + GROUPS_DN;
    private static final String OPERATOR_GROUP_DN = "cn=operators," + GROUPS_DN;
    private static final String SERVICE_PASSWORD = "test-directory-reader";
    private static final String USER_PASSWORD = "test-directory-employee";
    private static final String SUBJECT = "00112233-4455-6677-8899-aabbccddeeff";

    @TempDir
    static Path tlsDirectory;

    private static InetAddress listenAddress;
    private static SSLServerSocketFactory serverSsl;
    private static SSLSocketFactory trustedClientSsl;
    private final List<RecordedSearch> searches = new CopyOnWriteArrayList<>();
    private InMemoryDirectoryServer directory;
    private LdapDirectoryClient client;
    private LdapConnectionConfiguration configuration;

    @BeforeAll
    static void createTestCertificate() throws Exception {
        Path keyStore = tlsDirectory.resolve("directory.jks");
        String password = "fixture-keystore-password";
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ResultCode result = ManageCertificates.main(InputStream.nullInputStream(), output, output,
                "generate-self-signed-certificate", "--keystore", keyStore.toString(),
                "--keystore-type", "JKS", "--keystore-password", password, "--alias", "directory",
                "--subject-dn", "CN=localhost", "--subject-alternative-name-dns", "localhost");
        assertThat(result).withFailMessage(output::toString).isEqualTo(ResultCode.SUCCESS);

        KeyStoreKeyManager keyManager = new KeyStoreKeyManager(keyStore.toFile(), password.toCharArray(),
                "JKS", "directory");
        SSLUtil server = new SSLUtil(keyManager, null);
        serverSsl = server.createSSLServerSocketFactory();
        trustedClientSsl = new SSLUtil(new TrustStoreTrustManager(keyStore.toFile(), password.toCharArray(),
                "JKS", true)).createSSLSocketFactory();
        listenAddress = InetAddress.getByName("localhost");
    }

    @AfterEach
    void shutDownDirectory() {
        if (directory != null) {
            directory.shutDown(true);
        }
    }

    @Test
    void lookupRequestsMemberOfOnTheUserEntry() throws Exception {
        start(USERS_DN, null);
        directory.add(user(USER_DN, List.of(REVIEWER_GROUP_DN)));

        client.lookup(configuration, SERVICE_PASSWORD, "alice");

        assertThat(searches).hasSize(1);
        assertThat(searches.get(0).attributes()).contains("memberOf");
        assertThat(searches.get(0).baseDn()).isEqualTo(USERS_DN);
    }

    @Test
    void memberOfMembershipIsReturnedWithoutGroupSearch() throws Exception {
        start(USERS_DN, null);
        directory.add(user(USER_DN, List.of("cn=Reviewers," + GROUPS_DN)));

        Set<String> groups = client.groups(configuration, SERVICE_PASSWORD, "alice");

        assertThat(groups).hasSize(1);
        assertThat(new DN(groups.iterator().next())).isEqualTo(new DN(REVIEWER_GROUP_DN));
        assertThat(searches).hasSize(1);
        assertThat(searches.get(0).attributes()).contains("memberOf");
        assertThat(searches.get(0).baseDn()).isEqualTo(USERS_DN);
    }

    @Test
    void missingMemberOfFallsBackToGroupSideSearchWithDerivedGroupsBase() throws Exception {
        start(USERS_DN, null);
        directory.add(user(USER_DN, null));
        directory.add(groupOfNames(REVIEWER_GROUP_DN, USER_DN));
        directory.add(posixGroup(OPERATOR_GROUP_DN, "alice"));

        Set<String> groups = client.groups(configuration, SERVICE_PASSWORD, "alice");

        assertThat(groups).hasSize(2);
        assertThat(groups.stream().map(LdapDirectoryClientGroupTest::dn).toList())
                .contains(new DN(REVIEWER_GROUP_DN), new DN(OPERATOR_GROUP_DN));
        assertThat(searches).hasSize(2);
        assertThat(searches.get(0).attributes()).contains("memberOf");
        RecordedSearch groupSearch = searches.get(1);
        assertThat(groupSearch.baseDn()).isEqualTo(GROUPS_DN);
        assertThat(groupSearch.filter().toLowerCase(java.util.Locale.ROOT))
                .contains("objectclass=groupofnames", "member=" + USER_DN)
                .contains("objectclass=posixgroup", "memberuid=alice");
        assertThat(groupSearch.timeLimitSeconds()).isEqualTo(2);
        assertThat(groupSearch.sizeLimit()).isPositive();
    }

    @Test
    void configuredGroupBaseOverridesTheDerivedGroupsContainer() throws Exception {
        String explicitBase = "cn=teams," + ROOT_DN;
        LdapAccessProperties properties = new LdapAccessProperties();
        properties.setGroupBaseDn(explicitBase);
        start(USERS_DN, properties);
        directory.add(container(explicitBase, "teams"));
        String teamGroupDn = "cn=reviewers," + explicitBase;
        directory.add(groupOfNames(teamGroupDn, USER_DN));
        directory.add(user(USER_DN, null));

        Set<String> groups = client.groups(configuration, SERVICE_PASSWORD, "alice");

        assertThat(groups).hasSize(1);
        assertThat(new DN(groups.iterator().next())).isEqualTo(new DN(teamGroupDn));
        assertThat(searches).hasSize(2);
        assertThat(searches.get(1).baseDn()).isEqualTo(explicitBase);
    }

    @Test
    void groupOutsideTheDerivedGroupsBaseIsNotReturnedWithoutExplicitGroupBase() throws Exception {
        start(USERS_DN, null);
        directory.add(user(USER_DN, null));
        directory.add(groupOfNames("cn=foreign," + ROOT_DN, USER_DN));

        Set<String> groups = client.groups(configuration, SERVICE_PASSWORD, "alice");

        assertThat(groups).isEmpty();
        assertThat(searches).hasSize(2);
        assertThat(searches.get(1).baseDn()).isEqualTo(GROUPS_DN);
    }

    @Test
    void nonDerivableUserBaseWithoutMemberOfFailsClosedWithoutFallbackSearch() throws Exception {
        String peopleBase = "ou=people," + ROOT_DN;
        start(peopleBase, null);
        directory.add(container(peopleBase, "people"));
        directory.add(user("uid=alice," + peopleBase, null));

        Set<String> groups = client.groups(configuration, SERVICE_PASSWORD, "alice");

        assertThat(groups).isEmpty();
        assertThat(searches).hasSize(1);
        assertThat(searches.get(0).attributes()).contains("memberOf");
    }

    @Test
    void malformedMemberOfDnFailsClosed() throws Exception {
        start(USERS_DN, null);
        directory.add(user(USER_DN, List.of("not-a-dn")));

        assertThatThrownBy(() -> client.groups(configuration, SERVICE_PASSWORD, "alice"))
                .isInstanceOfSatisfying(LdapDirectoryException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(UNAVAILABLE));
        assertThat(searches).hasSize(1);
    }

    @Test
    void blankMemberOfValueFailsClosed() throws Exception {
        start(USERS_DN, null);
        directory.add(user(USER_DN, List.of(" ")));

        assertThatThrownBy(() -> client.groups(configuration, SERVICE_PASSWORD, "alice"))
                .isInstanceOfSatisfying(LdapDirectoryException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(UNAVAILABLE));
    }

    private void start(String userBase, LdapAccessProperties properties) throws Exception {
        InMemoryListenerConfig listener = InMemoryListenerConfig.createLDAPSConfig(
                "directory", listenAddress, 0, serverSsl, null);
        InMemoryDirectoryServerConfig memoryConfig = new InMemoryDirectoryServerConfig(ROOT_DN);
        memoryConfig.setListenerConfigs(listener);
        memoryConfig.setSchema(null);
        memoryConfig.setGenerateOperationalAttributes(false);
        memoryConfig.setAuthenticationRequiredOperationTypes(OperationType.SEARCH);
        memoryConfig.addAdditionalBindCredentials(BIND_DN, SERVICE_PASSWORD);
        memoryConfig.addInMemoryOperationInterceptor(new InMemoryOperationInterceptor() {
            @Override
            public void processSearchRequest(InMemoryInterceptedSearchRequest request) {
                var search = request.getRequest();
                searches.add(new RecordedSearch(search.getBaseDN(), search.getFilter().toString(),
                        List.copyOf(search.getAttributeList()), search.getSizeLimit(),
                        search.getTimeLimitSeconds()));
            }
        });
        directory = new InMemoryDirectoryServer(memoryConfig);
        directory.startListening();
        directory.add(new Entry(ROOT_DN, new Attribute("objectClass", "top", "domain"),
                new Attribute("dc", "example")));
        directory.add(container(ACCOUNTS_DN, "accounts"));
        if (!userBase.startsWith("ou=")) {
            directory.add(container(USERS_DN, "users"));
            directory.add(container(GROUPS_DN, "groups"));
        }
        String url = "ldaps://localhost:" + directory.getListenPort();
        configuration = new LdapConnectionConfiguration(AUTHORITY, url, LdapDirectoryType.OPENLDAP,
                userBase, null, BIND_DN);
        LdapAccessProperties configured = properties == null ? new LdapAccessProperties() : properties;
        configured.setEnabled(true);
        configured.setApprovedEndpoints(Map.of(AUTHORITY, Set.of(url)));
        client = new LdapDirectoryClient(configured, () -> trustedClientSsl);
    }

    private static DN dn(String value) {
        try {
            return new DN(value);
        } catch (Exception malformed) {
            throw new IllegalStateException(malformed);
        }
    }

    private static Entry container(String dn, String value) {
        return new Entry(dn, new Attribute("objectClass", "top", "organizationalUnit"),
                new Attribute("ou", value), new Attribute("cn", value));
    }

    private static Entry user(String dn, List<String> memberOf) {
        Entry entry = new Entry(dn, new Attribute("objectClass", "top", "inetOrgPerson"),
                new Attribute("uid", "alice"), new Attribute("displayName", "Alice Example"),
                new Attribute("mail", "alice@example.org"), new Attribute("userPassword", USER_PASSWORD),
                new Attribute("entryUUID", SUBJECT));
        if (memberOf != null) {
            entry.addAttribute(new Attribute("memberOf", memberOf));
        }
        return entry;
    }

    private static Entry groupOfNames(String dn, String memberDn) {
        return new Entry(dn, new Attribute("objectClass", "top", "groupOfNames"),
                new Attribute("cn", "reviewers"), new Attribute("member", memberDn));
    }

    private static Entry posixGroup(String dn, String memberUid) {
        return new Entry(dn, new Attribute("objectClass", "top", "posixGroup"),
                new Attribute("cn", "operators"), new Attribute("gidNumber", "1000"),
                new Attribute("memberUid", memberUid));
    }

    private record RecordedSearch(String baseDn, String filter, List<String> attributes, int sizeLimit,
                                  int timeLimitSeconds) { }
}
