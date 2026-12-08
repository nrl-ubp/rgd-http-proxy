package com.ubp.rgd.proxy.security;

import com.ubp.rgd.proxy.rest.DownstreamAuthorization;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.security.auth.Subject;

/**
 * The {@code Authorization} header sent to the proxied servers: the same Kerberos scheme for all of them,
 * for the service principal of each one.
 * <ol>
 *     <li>If a basic-auth user identity (Subject) was retained for this request, obtain a
 *         client-to-service ticket <em>as that user</em> for the SPN of the server and send
 *         it as {@code Negotiate}.</li>
 *     <li>Otherwise, if Kerberos delegation is enabled and the inbound request carried a
 *         {@code Negotiate} token, perform constrained delegation to the SPN of the server.</li>
 *     <li>Otherwise, forward the inbound {@code Authorization} header unchanged.</li>
 * </ol>
 */
@ApplicationScoped
public class KerberosDownstreamAuthorization implements DownstreamAuthorization {

    private static final Logger LOG = LoggerFactory.getLogger(KerberosDownstreamAuthorization.class);

    private static final String NEGOTIATE = "Negotiate ";

    @ConfigProperty(name = "proxy.kerberos.service-principal-name")
    String kerbServicePrincipal;

    @ConfigProperty(name = "proxy.kerberos.keytab-path")
    String kerbKeytabPath;

    @ConfigProperty(name = "proxy.kerberos.delegation-enabled", defaultValue = "false")
    boolean delegationEnabled;

    /**
     * Internal security context
     */
    @Inject
    SecurityContext proxySecurityContext;

    @Override
    public String resolve(String inboundAuthorization, String targetServicePrincipal) {
        if (targetServicePrincipal == null) {
            LOG.warn("No Kerberos service principal for the proxied server. Keeping Authorization header unchanged.");
            return inboundAuthorization;
        }

        // 1) Basic-auth identity available -> client-to-service ticket as this user.
        Subject userSubject = proxySecurityContext != null ? proxySecurityContext.getUserSubject() : null;
        if (userSubject != null) {
            String token = SecurityUtils.getClientToServiceToken(userSubject, targetServicePrincipal);
            if (token != null) {
                LOG.debug("Obtained client-to-service ticket for downstream call to SPN: {}", targetServicePrincipal);
                return NEGOTIATE + token;
            }
            LOG.warn("Could not obtain a client-to-service ticket for the basic-auth user; falling back.");
        }

        // 2) Incoming Kerberos + delegation enabled -> constrained delegation.
        if (delegationEnabled && inboundAuthorization != null && inboundAuthorization.startsWith(NEGOTIATE)) {
            String token = inboundAuthorization.substring(NEGOTIATE.length());
            String delegatedTokenStr = SecurityUtils.getDelegationTicket(
                    token, kerbServicePrincipal, kerbKeytabPath, targetServicePrincipal);
            if (delegatedTokenStr != null) {
                LOG.info("Kerberos delegation successful, adding delegated token to request.");
                return NEGOTIATE + delegatedTokenStr;
            }
            LOG.warn("Kerberos delegation failed to obtain a service ticket.");
        }

        // 3) Default: forward the inbound Authorization header unchanged (may be null).
        LOG.warn("No user subject nor delegation has been found in original request. Keeping Authorization header unchanged.");
        return inboundAuthorization;
    }
}
