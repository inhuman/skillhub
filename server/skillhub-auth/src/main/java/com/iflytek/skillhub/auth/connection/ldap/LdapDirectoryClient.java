package com.iflytek.skillhub.auth.connection.ldap;

import static com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryException.Reason.AMBIGUOUS_IDENTITY;
import static com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryException.Reason.INVALID_CONFIGURATION;
import static com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryException.Reason.INVALID_CREDENTIALS;
import static com.iflytek.skillhub.auth.connection.ldap.LdapDirectoryException.Reason.UNAVAILABLE;

import com.unboundid.ldap.sdk.DN;
import com.unboundid.ldap.sdk.DereferencePolicy;
import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPConnectionOptions;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchRequest;
import com.unboundid.ldap.sdk.SearchResultEntry;
import com.unboundid.ldap.sdk.SearchResultListener;
import com.unboundid.ldap.sdk.SearchResultReference;
import com.unboundid.ldap.sdk.SearchScope;
import com.unboundid.ldap.sdk.SimpleBindRequest;
import com.unboundid.ldap.sdk.StartTLSPostConnectProcessor;
import com.unboundid.util.args.IPAddressArgumentValueValidator;
import com.unboundid.util.ssl.HostNameSSLSocketVerifier;
import com.unboundid.util.ssl.SSLSocketVerifier;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.net.SocketFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class LdapDirectoryClient {
    private static final int CONNECT_TIMEOUT_MILLIS = 2000;
    private static final int SEARCH_TIMEOUT_SECONDS = 2;
    private static final int RESPONSE_TIMEOUT_MILLIS = 3000;
    private static final int MAX_MESSAGE_BYTES = 256 * 1024;
    private static final int MAX_CONCURRENT_REQUESTS = 8;
    private static final int MAX_CONCURRENT_PER_AUTHORITY = 2;
    private static final int MAX_LOGIN_LENGTH = 512;
    private static final int MAX_PASSWORD_LENGTH = 4096;
    private static final Pattern OPENLDAP_STABLE_TOKEN = Pattern.compile("[A-Za-z0-9._:@+=-]{1,128}");
    private static final Pattern HEX_32 = Pattern.compile("[0-9A-Fa-f]{32}");
    private static final String DEFAULT_OPENLDAP_SUBJECT_ATTRIBUTE = "entryUUID";
    private static final String OPENLDAP_ACCOUNT_LOCK_ATTRIBUTE = "nsAccountLock";
    private static final LDAPConnectionOptions CONNECTION_OPTIONS = connectionOptions();
    private static final Filter OPENLDAP_ENTRIES = Filter.createNOTFilter(Filter.createORFilter(
            Filter.createEqualityFilter("objectClass", "alias"),
            Filter.createEqualityFilter("objectClass", "referral")));
    private static final Filter AD_USERS = Filter.createANDFilter(
            Filter.createEqualityFilter("objectClass", "user"),
            Filter.createNOTFilter(Filter.createEqualityFilter("objectClass", "computer")));

    private final LdapAccessProperties accessProperties;
    private final Supplier<SSLSocketFactory> tlsFactory;
    private final Map<String, Integer> activeByAuthority = new HashMap<>();
    private int activeRequests;

    @Autowired
    public LdapDirectoryClient(LdapAccessProperties accessProperties) {
        this(accessProperties, LdapDirectoryClient::jvmDefaultSocketFactory);
    }

    LdapDirectoryClient(LdapAccessProperties accessProperties, Supplier<SSLSocketFactory> tlsFactory) {
        this.accessProperties = accessProperties;
        this.tlsFactory = tlsFactory;
    }

    public void probe(LdapConnectionConfiguration configuration, String servicePassword) {
        withServiceConnection(configuration, servicePassword, service -> {
            SearchResultEntry root = search(service, configuration.baseDn(), SearchScope.BASE,
                    Filter.createPresenceFilter("objectClass"), "1.1");
            if (root == null || !parsedDn(root.getDN()).equals(parsedDn(configuration.baseDn()))) {
                throw new LdapDirectoryException(INVALID_CONFIGURATION);
            }
            return null;
        });
    }

    public LdapDirectoryIdentity lookup(
            LdapConnectionConfiguration configuration, String servicePassword, String loginName) {
        requireLoginName(loginName);
        return withServiceConnection(configuration, servicePassword,
                service -> findIdentity(service, configuration, loginName).identity());
    }

    public LdapDirectoryIdentity authenticate(
            LdapConnectionConfiguration configuration, String servicePassword, String loginName, String password) {
        requireLoginName(loginName);
        if (!validPassword(password)) {
            throw new LdapDirectoryException(INVALID_CREDENTIALS);
        }
        return withServiceConnection(configuration, servicePassword, service -> {
            DirectoryMatch beforeBind = findIdentity(service, configuration, loginName);
            // Use the same directory server address while preserving TLS verification of the approved host.
            try (LDAPConnection user = open(configuration, service.getConnectedInetAddress())) {
                bind(user, beforeBind.dn().toString(), password, true);
            }
            DirectoryMatch afterBind = findIdentity(service, configuration, loginName);
            if (!beforeBind.dn().equals(afterBind.dn())
                    || !beforeBind.identity().subject().equals(afterBind.identity().subject())) {
                throw new LdapDirectoryException(INVALID_CREDENTIALS);
            }
            return afterBind.identity();
        });
    }

    private <T> T withServiceConnection(
            LdapConnectionConfiguration configuration, String password, Function<LDAPConnection, T> operation) {
        accessProperties.validateApproval(configuration);
        if (!validPassword(password)) {
            throw new LdapDirectoryException(INVALID_CONFIGURATION);
        }
        String authority = configuration.authority();
        acquireSlot(authority);
        try (LDAPConnection service = open(configuration, null)) {
            bind(service, configuration.bindDn(), password, false);
            return operation.apply(service);
        } finally {
            releaseSlot(authority);
        }
    }

    private LDAPConnection open(LdapConnectionConfiguration configuration, InetAddress address) {
        URI endpoint = URI.create(configuration.url());
        String host = endpoint.getHost();
        if (host.startsWith("[")) {
            host = host.substring(1, host.length() - 1);
        }
        int port = endpoint.getPort();
        boolean directTls = endpoint.getScheme().equals("ldaps");
        SSLSocketFactory ssl = tlsFactory.get();
        LDAPConnection connection = new LDAPConnection(
                directTls ? ssl : SocketFactory.getDefault(), CONNECTION_OPTIONS);
        try {
            if (address == null) {
                connection.connect(host, port);
            } else {
                connection.connect(host, address, port, CONNECT_TIMEOUT_MILLIS);
            }
            if (!directTls) {
                new StartTLSPostConnectProcessor(ssl).processPreAuthenticatedConnection(connection);
            }
            return connection;
        } catch (LDAPException exception) {
            connection.close();
            throw new LdapDirectoryException(UNAVAILABLE);
        }
    }

    private static void bind(LDAPConnection connection, String dn, String password, boolean userBind) {
        try {
            connection.bind(new SimpleBindRequest(dn, password));
        } catch (LDAPException exception) {
            ResultCode code = exception.getResultCode();
            if (code == ResultCode.INVALID_CREDENTIALS || code == ResultCode.NO_SUCH_OBJECT) {
                throw new LdapDirectoryException(userBind ? INVALID_CREDENTIALS : INVALID_CONFIGURATION);
            }
            throw classifyDirectoryFailure(code);
        }
    }

    private DirectoryMatch findIdentity(
            LDAPConnection service, LdapConnectionConfiguration configuration, String loginName) {
        boolean openLdap = configuration.directoryType() == LdapDirectoryType.OPENLDAP;
        Filter filter = Filter.createANDFilter(openLdap ? OPENLDAP_ENTRIES : AD_USERS,
                Filter.createEqualityFilter(configuration.loginAttribute(), loginName));
        String subjectAttribute = openLdap
                ? accessProperties.getStableIdentifierAttribute() : "objectGUID";
        SearchResultEntry entry = search(service, configuration.baseDn(), SearchScope.SUB, filter,
                openLdap
                        ? new String[]{subjectAttribute, OPENLDAP_ACCOUNT_LOCK_ATTRIBUTE, "displayName", "mail"}
                        : new String[]{subjectAttribute, "displayName", "mail"});
        return match(entry, configuration, loginName, openLdap, subjectAttribute);
    }

    private DirectoryMatch match(SearchResultEntry entry, LdapConnectionConfiguration configuration,
                                 String loginName, boolean openLdap, String subjectAttribute) {
        if (entry == null) {
            throw new LdapDirectoryException(INVALID_CREDENTIALS);
        }
        DN dn = parsedDn(entry.getDN());
        if (!dn.isDescendantOf(parsedDn(configuration.baseDn()), true) || dn.equals(parsedDn(configuration.bindDn()))) {
            throw new LdapDirectoryException(INVALID_CREDENTIALS);
        }
        if (openLdap && accountLocked(entry)) {
            throw new LdapDirectoryException(INVALID_CREDENTIALS);
        }
        String subject = openLdap ? stableIdentifier(entry, subjectAttribute) : objectGuid(entry);
        return new DirectoryMatch(dn, new LdapDirectoryIdentity(subject, loginName,
                optionalProfileValue(entry, "displayName", 512), optionalProfileValue(entry, "mail", 320)));
    }

    private static boolean accountLocked(SearchResultEntry entry) {
        String[] values = entry.getAttributeValues(OPENLDAP_ACCOUNT_LOCK_ATTRIBUTE);
        if (values == null) {
            return false;
        }
        for (String value : values) {
            if (value != null && value.strip().equalsIgnoreCase("true")) {
                return true;
            }
        }
        return false;
    }

    /** Strict canonicalization of the stable directory identifier; no fallback to login or profile attributes. */
    private static String stableIdentifier(SearchResultEntry entry, String attribute) {
        String[] values = entry.getAttributeValues(attribute);
        if (values == null || values.length != 1 || values[0] == null || values[0].isBlank()) {
            throw new LdapDirectoryException(UNAVAILABLE);
        }
        String value = values[0];
        if (DEFAULT_OPENLDAP_SUBJECT_ATTRIBUTE.equalsIgnoreCase(attribute)) {
            return entryUuid(value);
        }
        String canonicalUuid = canonicalUuidOrNull(value);
        if (canonicalUuid != null) {
            return canonicalUuid;
        }
        if (OPENLDAP_STABLE_TOKEN.matcher(value).matches()) {
            return value;
        }
        throw new LdapDirectoryException(UNAVAILABLE);
    }

    private static String canonicalUuidOrNull(String value) {
        if (value.length() == 36) {
            try {
                String canonical = UUID.fromString(value).toString();
                if (canonical.equalsIgnoreCase(value)) {
                    return canonical;
                }
            } catch (IllegalArgumentException invalid) {
                return null;
            }
            return null;
        }
        if (HEX_32.matcher(value).matches()) {
            String lower = value.toLowerCase(Locale.ROOT);
            return lower.substring(0, 8) + "-" + lower.substring(8, 12) + "-" + lower.substring(12, 16)
                    + "-" + lower.substring(16, 20) + "-" + lower.substring(20);
        }
        return null;
    }

    private static String entryUuid(String value) {
        if (value.length() == 36) {
            try {
                String canonical = UUID.fromString(value).toString();
                if (canonical.equalsIgnoreCase(value)) {
                    return canonical;
                }
            } catch (IllegalArgumentException exception) {
                throw new LdapDirectoryException(UNAVAILABLE);
            }
        }
        throw new LdapDirectoryException(UNAVAILABLE);
    }

    private static SearchResultEntry search(LDAPConnection connection, String baseDn, SearchScope scope,
                                           Filter filter, String... attributes) {
        UniqueEntry result = new UniqueEntry();
        SearchRequest request = new SearchRequest(result, baseDn, scope, DereferencePolicy.NEVER,
                2, SEARCH_TIMEOUT_SECONDS, false, filter, attributes);
        try {
            connection.search(request);
            return result.entry;
        } catch (LDAPException exception) {
            ResultCode code = exception.getResultCode();
            if (code == ResultCode.SIZE_LIMIT_EXCEEDED) {
                throw new LdapDirectoryException(AMBIGUOUS_IDENTITY);
            }
            throw classifyDirectoryFailure(code);
        }
    }

    private static DN parsedDn(String value) {
        try {
            return new DN(value);
        } catch (LDAPException exception) {
            throw new LdapDirectoryException(UNAVAILABLE);
        }
    }

    private static String objectGuid(SearchResultEntry entry) {
        byte[][] values = entry.getAttributeValueByteArrays("objectGUID");
        if (values == null || values.length != 1 || values[0].length != 16) {
            throw new LdapDirectoryException(UNAVAILABLE);
        }
        // Active Directory stores the first three UUID fields little-endian and the last two in network order.
        ByteBuffer bytes = ByteBuffer.wrap(values[0]).order(ByteOrder.LITTLE_ENDIAN);
        long first = Integer.toUnsignedLong(bytes.getInt());
        long second = Short.toUnsignedLong(bytes.getShort());
        long third = Short.toUnsignedLong(bytes.getShort());
        return new UUID((first << 32) | (second << 16) | third,
                bytes.order(ByteOrder.BIG_ENDIAN).getLong()).toString();
    }

    private static String optionalProfileValue(SearchResultEntry entry, String attribute, int maximumLength) {
        String[] values = entry.getAttributeValues(attribute);
        if (values == null || values.length != 1 || values[0].isBlank() || values[0].length() > maximumLength
                || values[0].chars().anyMatch(Character::isISOControl)) {
            return null;
        }
        return values[0];
    }

    private static LdapDirectoryException classifyDirectoryFailure(ResultCode code) {
        if (code == ResultCode.NO_SUCH_OBJECT || code == ResultCode.INSUFFICIENT_ACCESS_RIGHTS
                || code == ResultCode.INVALID_DN_SYNTAX || code == ResultCode.INAPPROPRIATE_MATCHING
                || code == ResultCode.UNDEFINED_ATTRIBUTE_TYPE || code == ResultCode.FILTER_ERROR) {
            return new LdapDirectoryException(INVALID_CONFIGURATION);
        }
        return new LdapDirectoryException(UNAVAILABLE);
    }

    private static void requireLoginName(String loginName) {
        if (loginName == null || loginName.length() > MAX_LOGIN_LENGTH || loginName.isBlank()
                || loginName.codePoints().anyMatch(c -> Character.isISOControl(c) || isUnpairedSurrogate(c))) {
            throw new LdapDirectoryException(INVALID_CREDENTIALS);
        }
    }

    private static boolean validPassword(String password) {
        return password != null && password.length() <= MAX_PASSWORD_LENGTH && !password.isBlank()
                && password.codePoints().noneMatch(LdapDirectoryClient::isUnpairedSurrogate);
    }

    private static boolean isUnpairedSurrogate(int codePoint) {
        return codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE;
    }

    private synchronized void acquireSlot(String authority) {
        int directoryRequests = activeByAuthority.getOrDefault(authority, 0);
        if (activeRequests >= MAX_CONCURRENT_REQUESTS || directoryRequests >= MAX_CONCURRENT_PER_AUTHORITY) {
            throw new LdapDirectoryException(UNAVAILABLE);
        }
        activeByAuthority.put(authority, directoryRequests + 1);
        activeRequests++;
    }

    private synchronized void releaseSlot(String authority) {
        int directoryRequests = activeByAuthority.get(authority);
        if (directoryRequests == 1) {
            activeByAuthority.remove(authority);
        } else {
            activeByAuthority.put(authority, directoryRequests - 1);
        }
        activeRequests--;
    }

    private static LDAPConnectionOptions connectionOptions() {
        LDAPConnectionOptions options = new LDAPConnectionOptions();
        options.setConnectTimeoutMillis(CONNECT_TIMEOUT_MILLIS);
        options.setResponseTimeoutMillis(RESPONSE_TIMEOUT_MILLIS);
        options.setFollowReferrals(false);
        options.setUseSchema(false);
        options.setUseSynchronousMode(true);
        options.setMaxMessageSize(MAX_MESSAGE_BYTES);
        options.setSSLSocketVerifier(new EndpointVerifier());
        return options;
    }

    private static final class EndpointVerifier extends SSLSocketVerifier {
        private final HostNameSSLSocketVerifier dns = new HostNameSSLSocketVerifier(true, false);

        @Override
        public void verifySSLSocket(String host, int port, SSLSocket socket) throws LDAPException {
            if (!IPAddressArgumentValueValidator.isValidNumericIPAddress(host)) {
                dns.verifySSLSocket(host, port, socket);
                return;
            }
            // The SDK's hostname verifier accepts any trusted certificate for a loopback IP.
            // IP endpoints must match an IP SAN, including loopback and private addresses.
            try {
                var expected = InetAddress.getByName(host);
                var certificate = (X509Certificate) socket.getSession().getPeerCertificates()[0];
                var names = certificate.getSubjectAlternativeNames();
                if (names != null) {
                    for (var name : names) {
                        if (Integer.valueOf(7).equals(name.get(0)) && name.get(1) instanceof String address
                                && IPAddressArgumentValueValidator.isValidNumericIPAddress(address)
                                && expected.equals(InetAddress.getByName(address))) {
                            return;
                        }
                    }
                }
            } catch (UnknownHostException | SSLPeerUnverifiedException | CertificateParsingException invalid) {
                throw new LDAPException(ResultCode.CONNECT_ERROR, "Unable to verify directory endpoint address");
            }
            throw new LDAPException(ResultCode.CONNECT_ERROR, "Directory certificate does not match endpoint address");
        }
    }

    private static SSLSocketFactory jvmDefaultSocketFactory() {
        try {
            return SSLContext.getDefault().getSocketFactory();
        } catch (NoSuchAlgorithmException exception) {
            throw new LdapDirectoryException(UNAVAILABLE);
        }
    }

    private record DirectoryMatch(DN dn, LdapDirectoryIdentity identity) {
        @Override
        public String toString() {
            return "DirectoryMatch[redacted]";
        }
    }

    private static final class UniqueEntry implements SearchResultListener {
        private SearchResultEntry entry;

        @Override
        public void searchEntryReturned(SearchResultEntry received) {
            if (entry != null) {
                throw new LdapDirectoryException(AMBIGUOUS_IDENTITY);
            }
            entry = received;
        }

        @Override
        public void searchReferenceReturned(SearchResultReference reference) {
            throw new LdapDirectoryException(UNAVAILABLE);
        }
    }
}
