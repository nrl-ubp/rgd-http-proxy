package com.ubp.rgd.proxy.tools;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Date;

/**
 * Use this program to generate the keys and certificates of DEVELOPMENT servers, in {@code ./config/certs}:
 * <ul>
 *     <li>{@code private_key.pem} and {@code certificate.pem}: a self-signed server certificate;</li>
 *     <li>{@code serverkeystore.p12}: the server certificate and its key, for HTTPS (when absent);</li>
 *     <li>{@code client-keystore.p12}: a self-signed client certificate and its key, sent by the proxy to the
 *         proxied servers ({@code proxy.ssl.keystore.*}, when absent);</li>
 *     <li>{@code client-truststore.p12}: the certificate of {@code serverkeystore.p12}, trusted by the proxy
 *         when it calls the proxied servers ({@code proxy.ssl.truststore.*}, when absent).</li>
 * </ul>
 * The certificates are valid for {@code localhost}. Every store is a PKCS12 file protected by {@value #PASSWORD},
 * the default password of the {@code proxy.ssl.*} properties. Use them in development environment ONLY.
 */
public class KeyAndCertificateGenerator {

    /** The password of every generated store. */
    public static final String PASSWORD = "changeit";

    public static final String SERVER_KEYSTORE = "serverkeystore.p12";
    public static final String CLIENT_KEYSTORE = "client-keystore.p12";
    public static final String CLIENT_TRUSTSTORE = "client-truststore.p12";

    static final String SERVER_ALIAS = "server-cert";
    static final String CLIENT_ALIAS = "client-cert";

    public static void main(String[] args) throws Exception {
        generate(Path.of("./config/certs"));
    }

    /**
     * Generate the keys, certificates and stores in a directory. The stores that already exist are kept.
     *
     * @param certsDir the directory, e.g. {@code ./config/certs}
     */
    public static void generate(Path certsDir) throws Exception {
        Files.createDirectories(certsDir);

        KeyPair keyPair = generateKeyPair();
        X509Certificate certificate = generateCertificate(keyPair, "localhost");
        saveToPEM(certsDir.resolve("private_key.pem"), keyPair.getPrivate());
        saveToPEM(certsDir.resolve("certificate.pem"), certificate);
        System.out.println("Private key and certificate generated successfully!");

        Path serverKeystore = certsDir.resolve(SERVER_KEYSTORE);
        if (!Files.exists(serverKeystore)) {
            saveKeyStore(serverKeystore, SERVER_ALIAS, keyPair.getPrivate(), certificate);
            System.out.println("Server keystore saved: " + serverKeystore);
        } else {
            System.out.println("Server keystore already exists: " + serverKeystore);
        }

        Path clientKeystore = certsDir.resolve(CLIENT_KEYSTORE);
        if (!Files.exists(clientKeystore)) {
            KeyPair clientKeyPair = generateKeyPair();
            saveKeyStore(clientKeystore, CLIENT_ALIAS, clientKeyPair.getPrivate(),
                    generateCertificate(clientKeyPair, "rgd-proxy-client"));
            System.out.println("Client keystore saved: " + clientKeystore);
        } else {
            System.out.println("Client keystore already exists: " + clientKeystore);
        }

        Path clientTruststore = certsDir.resolve(CLIENT_TRUSTSTORE);
        if (!Files.exists(clientTruststore)) {
            // The certificate the server actually uses, which is not the new one when its keystore already existed
            saveTrustStore(clientTruststore, SERVER_ALIAS, certificateOf(serverKeystore));
            System.out.println("Client truststore saved, trusting the server certificate: " + clientTruststore);
        } else {
            System.out.println("Client truststore already exists: " + clientTruststore);
        }
    }

    public static KeyPair generateKeyPair() throws NoSuchAlgorithmException {
        KeyPairGenerator keyPairGenerator = KeyPairGenerator.getInstance("RSA");
        keyPairGenerator.initialize(2048); // 2048-bit RSA key
        return keyPairGenerator.generateKeyPair();
    }

    /**
     * @param keyPair    the key pair of the certificate
     * @param commonName the CN of the self-signed certificate
     * @return a certificate valid one year, for {@code localhost} and {@code 127.0.0.1}
     */
    public static X509Certificate generateCertificate(KeyPair keyPair, String commonName) throws Exception {
        X500Name subject = new X500Name("CN=" + commonName);
        BigInteger serialNumber = BigInteger.valueOf(System.currentTimeMillis());
        Date notBefore = new Date();
        Date notAfter = new Date(System.currentTimeMillis() + (365L * 24 * 60 * 60 * 1000)); // 1 year validity

        JcaX509v3CertificateBuilder certificateBuilder = new JcaX509v3CertificateBuilder(
                subject, serialNumber, notBefore, notAfter, subject, keyPair.getPublic()
        );
        // Without a subject alternative name, the hostname verification of the clients fails
        certificateBuilder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[]{
                new GeneralName(GeneralName.dNSName, "localhost"),
                new GeneralName(GeneralName.iPAddress, "127.0.0.1")}));

        ContentSigner contentSigner = new JcaContentSignerBuilder("SHA256WithRSA").build(keyPair.getPrivate());
        X509CertificateHolder certificateHolder = certificateBuilder.build(contentSigner);

        return new JcaX509CertificateConverter().getCertificate(certificateHolder);
    }

    /** Save a PKCS12 store holding a key and its certificate. */
    public static void saveKeyStore(Path target, String alias, PrivateKey key, X509Certificate certificate)
            throws IOException, GeneralSecurityException {
        KeyStore keyStore = emptyStore();
        keyStore.setKeyEntry(alias, key, PASSWORD.toCharArray(), new Certificate[]{certificate});
        store(keyStore, target);
    }

    /** Save a PKCS12 store trusting a certificate. */
    public static void saveTrustStore(Path target, String alias, X509Certificate certificate)
            throws IOException, GeneralSecurityException {
        KeyStore trustStore = emptyStore();
        trustStore.setCertificateEntry(alias, certificate);
        store(trustStore, target);
    }

    private static X509Certificate certificateOf(Path keystore) throws IOException, GeneralSecurityException {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            keyStore.load(in, PASSWORD.toCharArray());
        }
        String alias = keyStore.containsAlias(SERVER_ALIAS) ? SERVER_ALIAS : keyStore.aliases().nextElement();
        return (X509Certificate) keyStore.getCertificate(alias);
    }

    private static KeyStore emptyStore() throws IOException, GeneralSecurityException {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        return keyStore;
    }

    private static void store(KeyStore keyStore, Path target) throws IOException, GeneralSecurityException {
        try (OutputStream outputStream = Files.newOutputStream(target)) {
            keyStore.store(outputStream, PASSWORD.toCharArray());
        }
    }

    private static void saveToPEM(Path file, Object object) throws IOException {
        try (JcaPEMWriter pemWriter = new JcaPEMWriter(new FileWriter(file.toFile()))) {
            pemWriter.writeObject(object);
        }
    }
}
