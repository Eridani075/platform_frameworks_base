/*
 * SPDX-FileCopyrightText: 2025 Neoteric OS
 * SPDX-FileCopyrightText: 2026 The uwuAOSP Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.internal.util.custom;

import android.app.ActivityThread;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.hardware.security.keymint.Algorithm;
import android.hardware.security.keymint.EcCurve;
import android.hardware.security.keymint.KeyParameter;
import android.hardware.security.keymint.KeyPurpose;
import android.hardware.security.keymint.Tag;
import com.android.internal.security.keybox.KeyboxKeyParameters;
import android.os.Binder;
import android.os.Build;
import android.security.keystore.KeyProperties;
import android.system.keystore2.KeyDescriptor;
import android.util.Log;

import androidx.annotation.Nullable;

import com.android.internal.org.bouncycastle.asn1.ASN1Boolean;
import com.android.internal.org.bouncycastle.asn1.ASN1Encodable;
import com.android.internal.org.bouncycastle.asn1.ASN1Enumerated;
import com.android.internal.org.bouncycastle.asn1.ASN1Integer;
import com.android.internal.org.bouncycastle.asn1.ASN1ObjectIdentifier;
import com.android.internal.org.bouncycastle.asn1.ASN1OctetString;
import com.android.internal.org.bouncycastle.asn1.ASN1Sequence;
import com.android.internal.org.bouncycastle.asn1.DERNull;
import com.android.internal.org.bouncycastle.asn1.DEROctetString;
import com.android.internal.org.bouncycastle.asn1.DERSequence;
import com.android.internal.org.bouncycastle.asn1.DERSet;
import com.android.internal.org.bouncycastle.asn1.DERTaggedObject;
import com.android.internal.org.bouncycastle.asn1.x500.X500Name;
import com.android.internal.org.bouncycastle.asn1.x509.Extension;
import com.android.internal.org.bouncycastle.asn1.x509.KeyUsage;
import com.android.internal.org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import com.android.internal.org.bouncycastle.asn1.x509.Time;
import com.android.internal.org.bouncycastle.cert.X509CertificateHolder;
import com.android.internal.org.bouncycastle.cert.X509v3CertificateBuilder;
import com.android.internal.org.bouncycastle.jce.provider.BouncyCastleProvider;
import com.android.internal.org.bouncycastle.operator.ContentSigner;
import com.android.internal.org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import javax.security.auth.x500.X500Principal;

/**
 * @hide
 */
public final class KeyboxChainGenerator {

    private static final String TAG = "KeyboxChainGenerator";
    private static final boolean DEBUG = Log.isLoggable(TAG, Log.DEBUG);

    private static final int ATTESTATION_APPLICATION_ID_PACKAGE_INFOS_INDEX = 0;
    private static final int ATTESTATION_APPLICATION_ID_SIGNATURE_DIGESTS_INDEX = 1;
    private static final int ATTESTATION_PACKAGE_INFO_PACKAGE_NAME_INDEX = 0;
    private static final int ATTESTATION_PACKAGE_INFO_VERSION_INDEX = 1;

    public static List<Certificate> generateCertChain(int uid, KeyDescriptor descriptor,
            KeyGenParameters params, byte[] entropy) {
        GeneratedKeyMaterial keyMaterial = generateKeyMaterial(uid, descriptor, params, entropy);
        return keyMaterial != null ? keyMaterial.certificateChain : null;
    }

    public static List<Certificate> generateCertChainFromCert(int uid, KeyDescriptor descriptor,
            KeyGenParameters params, byte[] leafCertificateBytes) {
        if (leafCertificateBytes == null || leafCertificateBytes.length == 0) {
            Log.e(TAG, "Leaf certificate bytes are empty");
            return null;
        }
        try {
            X509Certificate leafCertificate = (X509Certificate) CertificateFactory.getInstance(
                    "X.509").generateCertificate(new ByteArrayInputStream(leafCertificateBytes));
            return generateCertChain(uid, descriptor, params, leafCertificate.getPublicKey());
        } catch (Exception e) {
            Log.e(TAG, "Failed to parse generated leaf certificate", e);
            return null;
        }
    }

    public static List<Certificate> generateCertChain(int uid, KeyDescriptor descriptor,
            KeyGenParameters params, PublicKey publicKey) {
        try {
            return buildCertificateChain(uid, descriptor, params, publicKey);
        } catch (Exception e) {
            Log.e(TAG, "Failed to build certificate chain", e);
            return null;
        }
    }

    public static GeneratedKeyMaterial generateKeyMaterial(int uid, KeyDescriptor descriptor,
            KeyGenParameters params, byte[] entropy) {
        if (!KeyProviderManager.isKeyboxAvailable(params.algorithm)) {
            dlog("No keybox available for algorithm: " + params.algorithm);
            return null;
        }
        dlog("Requested KeyPair with alias: " + descriptor.alias);
        int size = params.keySize;
        KeyPair kp;
        try {
            if (Objects.equals(params.algorithm, Algorithm.EC)) {
                dlog("Generating EC keypair of size " + size);
                kp = buildECKeyPair(params, entropy);
            } else if (Objects.equals(params.algorithm, Algorithm.RSA)) {
                dlog("Generating RSA keypair of size " + size);
                kp = buildRSAKeyPair(params, entropy);
            } else {
                dlog("Unsupported algorithm");
                return null;
            }

            List<Certificate> chain = buildCertificateChain(uid, descriptor, params, kp.getPublic());
            if (chain == null || chain.isEmpty()) {
                return null;
            }
            dlog("Successfully generated X500 Cert for alias: " + descriptor.alias);
            return new GeneratedKeyMaterial(kp, chain);
        } catch (Throwable t) {
            Log.e(TAG, Log.getStackTraceString(t));
        }
        return null;
    }

    private static List<Certificate> buildCertificateChain(int uid, KeyDescriptor descriptor,
            KeyGenParameters params, PublicKey publicKey) throws Exception {
        if (!KeyProviderManager.isKeyboxAvailable(params.algorithm)) {
            dlog("No keybox available for algorithm: " + params.algorithm);
            return null;
        }
        final String keyAlgorithm = Objects.equals(params.algorithm, Algorithm.EC)
                ? KeyProperties.KEY_ALGORITHM_EC
                : KeyProperties.KEY_ALGORITHM_RSA;
        X509v3CertificateBuilder certBuilder = new X509v3CertificateBuilder(
                KeyboxUtils.getCertificateHolder(keyAlgorithm).getSubject(),
                params.certificateSerial,
                new Time(params.certificateNotBefore),
                new Time(params.certificateNotAfter),
                params.certificateSubject,
                SubjectPublicKeyInfo.getInstance(ASN1Sequence.getInstance(publicKey.getEncoded()))
        );

        KeyUsage keyUsage = buildKeyUsage(params);
        certBuilder.addExtension(Extension.keyUsage, true, keyUsage);
        Extension attestationExtension = createExtension(params, uid);
        if (attestationExtension == null) {
            return null;
        }
        certBuilder.addExtension(attestationExtension);

        ContentSigner contentSigner;
        if (Objects.equals(params.algorithm, Algorithm.EC)) {
            contentSigner = new JcaContentSignerBuilder("SHA256withECDSA").build(
                    KeyboxUtils.getPrivateKey(KeyProperties.KEY_ALGORITHM_EC));
        } else {
            contentSigner = new JcaContentSignerBuilder("SHA256withRSA").build(
                    KeyboxUtils.getPrivateKey(KeyProperties.KEY_ALGORITHM_RSA));
        }
        X509CertificateHolder certHolder = certBuilder.build(contentSigner);
        Certificate leaf = KeyboxUtils.getCertificateFromHolder(certHolder);
        List<Certificate> chain = KeyboxUtils.getCertificateChain(keyAlgorithm);
        chain.add(0, leaf);
        return chain;
    }

    private static KeyUsage buildKeyUsage(KeyGenParameters params) {
        int usage = 0;
        if (params.purpose != null) {
            for (int purpose : params.purpose) {
                switch (purpose) {
                    case KeyPurpose.SIGN, KeyPurpose.VERIFY -> usage |= KeyUsage.digitalSignature;
                    case KeyPurpose.ENCRYPT, KeyPurpose.DECRYPT -> {
                        if (params.algorithm == Algorithm.RSA) {
                            usage |= KeyUsage.keyEncipherment;
                        } else {
                            usage |= KeyUsage.dataEncipherment;
                        }
                    }
                    case KeyPurpose.WRAP_KEY -> usage |= KeyUsage.keyEncipherment;
                    case KeyPurpose.AGREE_KEY -> usage |= KeyUsage.keyAgreement;
                    case KeyPurpose.ATTEST_KEY -> usage |= KeyUsage.keyCertSign;
                }
            }
        }
        if (usage == 0) {
            usage = KeyUsage.digitalSignature;
        }
        return new KeyUsage(usage);
    }

    private static ASN1Encodable[] fromIntList(List<Integer> list) {
        ASN1Encodable[] result = new ASN1Encodable[list.size()];
        for (int i = 0; i < list.size(); i++) {
            result[i] = new ASN1Integer(list.get(i));
        }
        return result;
    }

    private static Extension createExtension(KeyGenParameters params, int uid) {
        try {
            ASN1Encodable[] rootOfTrustEncodables = {
                    new DEROctetString(VerifiedBootState.getVerifiedBootKeyBytes()),
                    ASN1Boolean.TRUE,
                    new ASN1Enumerated(0),
                    new DEROctetString(VerifiedBootState.getVerifiedBootHashBytes())};

            ASN1Sequence rootOfTrustSeq = new DERSequence(rootOfTrustEncodables);

            var Apurpose = new DERSet(fromIntList(params.purpose));
            var Aalgorithm = new ASN1Integer(params.algorithm);
            var AkeySize = new ASN1Integer(params.keySize);
            var Adigest = new DERSet(fromIntList(params.digest));
            var AecCurve = new ASN1Integer(params.ecCurve);
            var AnoAuthRequired = DERNull.INSTANCE;

            // To be loaded
            var AosVersion = new ASN1Integer(getOsVersion());
            var AosPatchLevel = new ASN1Integer(getPatchLevel());

            var AapplicationID = createApplicationId(uid);
            var AbootPatchlevel = new ASN1Integer(getPatchLevelLong());
            var AvendorPatchLevel = new ASN1Integer(getPatchLevelLong());

            var AcreationDateTime = new ASN1Integer(System.currentTimeMillis());
            var Aorigin = new ASN1Integer(0);

            var purpose = new DERTaggedObject(true, 1, Apurpose);
            var algorithm = new DERTaggedObject(true, 2, Aalgorithm);
            var keySize = new DERTaggedObject(true, 3, AkeySize);
            var digest = new DERTaggedObject(true, 5, Adigest);
            var ecCurve = new DERTaggedObject(true, 10, AecCurve);
            var noAuthRequired = new DERTaggedObject(true, 503, AnoAuthRequired);
            var creationDateTime = new DERTaggedObject(true, 701, AcreationDateTime);
            var origin = new DERTaggedObject(true, 702, Aorigin);
            var rootOfTrust = new DERTaggedObject(true, 704, rootOfTrustSeq);
            var osVersion = new DERTaggedObject(true, 705, AosVersion);
            var osPatchLevel = new DERTaggedObject(true, 706, AosPatchLevel);
            var applicationID = new DERTaggedObject(true, 709, AapplicationID);
            var vendorPatchLevel = new DERTaggedObject(true, 718, AvendorPatchLevel);
            var bootPatchLevel = new DERTaggedObject(true, 719, AbootPatchlevel);

            List<ASN1Encodable> teeEnforcedList = new ArrayList<>();
            teeEnforcedList.add(purpose);
            teeEnforcedList.add(algorithm);
            teeEnforcedList.add(keySize);
            teeEnforcedList.add(digest);
            if (params.algorithm == Algorithm.EC) {
                teeEnforcedList.add(ecCurve);
            }
            teeEnforcedList.add(noAuthRequired);
            teeEnforcedList.add(origin);
            teeEnforcedList.add(rootOfTrust);
            teeEnforcedList.add(osVersion);
            teeEnforcedList.add(osPatchLevel);

            // Support device properties attestation (tags 710..717 must precede 718/719)
            if (hasBytes(params.brand)) {
                teeEnforcedList.add(new DERTaggedObject(true, 710, new DEROctetString(params.brand)));
            }
            if (hasBytes(params.device)) {
                teeEnforcedList.add(new DERTaggedObject(true, 711, new DEROctetString(params.device)));
            }
            if (hasBytes(params.product)) {
                teeEnforcedList.add(new DERTaggedObject(true, 712, new DEROctetString(params.product)));
            }
            if (hasBytes(params.manufacturer)) {
                teeEnforcedList.add(
                        new DERTaggedObject(true, 716, new DEROctetString(params.manufacturer)));
            }
            if (hasBytes(params.model)) {
                teeEnforcedList.add(new DERTaggedObject(true, 717, new DEROctetString(params.model)));
            }

            teeEnforcedList.add(vendorPatchLevel);
            teeEnforcedList.add(bootPatchLevel);

            ASN1Encodable[] teeEnforcedEncodables = teeEnforcedList.toArray(new ASN1Encodable[0]);

            // AuthorizationList tags must be in ascending order (701 before 709)
            ASN1Encodable[] softwareEnforced = {creationDateTime, applicationID};

            ASN1OctetString keyDescriptionOctetStr = getAsn1OctetString(teeEnforcedEncodables, softwareEnforced, params);

            return new Extension(new ASN1ObjectIdentifier("1.3.6.1.4.1.11129.2.1.17"), false, keyDescriptionOctetStr);
        } catch (Throwable t) {
            Log.e(TAG, Log.getStackTraceString(t));
        }
        return null;
    }

    private static int getOsVersion() {
        String release = Build.VERSION.RELEASE;
        int major = 0, minor = 0, patch = 0;

        String[] parts = release.split("\\.");
        if (parts.length > 0) major = Integer.parseInt(parts[0]);
        if (parts.length > 1) minor = Integer.parseInt(parts[1]);
        if (parts.length > 2) patch = Integer.parseInt(parts[2]);

        return major * 10000 + minor * 100 + patch;
    }

    private static int getPatchLevel() {
        return convertPatchLevel(Build.VERSION.SECURITY_PATCH, false);
    }

    private static int getPatchLevelLong() {
        return convertPatchLevel(Build.VERSION.SECURITY_PATCH, true);
    }

    private static int convertPatchLevel(String patchLevel, boolean longFormat) {
        try {
            String[] parts = patchLevel.split("-");
            int year = Integer.parseInt(parts[0]);
            int month = Integer.parseInt(parts[1]);
            if (longFormat) {
                int day = Integer.parseInt(parts[2]);
                return year * 10000 + month * 100 + day;
            } else {
                return year * 100 + month;
            }
        } catch (Exception e) {
            Log.e(TAG, "Invalid patch level: " + patchLevel, e);
            return 202404;
        }
    }

    private static ASN1OctetString getAsn1OctetString(ASN1Encodable[] teeEnforcedEncodables, ASN1Encodable[] softwareEnforcedEncodables, KeyGenParameters params) throws IOException {
        ASN1Integer attestationVersion = new ASN1Integer(100);
        ASN1Enumerated attestationSecurityLevel = new ASN1Enumerated(1);
        ASN1Integer keymasterVersion = new ASN1Integer(100);
        ASN1Enumerated keymasterSecurityLevel = new ASN1Enumerated(1);
        byte[] challenge = params.attestationChallenge != null
                ? params.attestationChallenge : new byte[0];
        ASN1OctetString attestationChallenge = new DEROctetString(challenge);
        ASN1OctetString uniqueId = new DEROctetString("".getBytes());
        ASN1Encodable softwareEnforced = new DERSequence(softwareEnforcedEncodables);
        ASN1Sequence teeEnforced = new DERSequence(teeEnforcedEncodables);

        ASN1Encodable[] keyDescriptionEncodables = {attestationVersion, attestationSecurityLevel, keymasterVersion,
                keymasterSecurityLevel, attestationChallenge, uniqueId, softwareEnforced, teeEnforced};

        ASN1Sequence keyDescriptionHackSeq = new DERSequence(keyDescriptionEncodables);

        return new DEROctetString(keyDescriptionHackSeq);
    }

    private static DEROctetString createApplicationId(int uid) throws Throwable {
        Context context = ActivityThread.currentApplication();
        if (context == null && ActivityThread.currentActivityThread() != null) {
            context = ActivityThread.currentActivityThread().getSystemContext();
        }
        if (context == null) {
            throw new IllegalStateException("createApplicationId: context not available from ActivityThread!");
        }

        PackageManager pm = context.getPackageManager();
        if (pm == null) {
            throw new IllegalStateException("createApplicationId: PackageManager not found!");
        }

        String[] packages = pm.getPackagesForUid(uid);
        if (packages == null || packages.length == 0) {
            throw new IllegalStateException("No packages found for UID: " + uid);
        }

        int size = packages.length;
        ASN1Encodable[] packageInfoAA = new ASN1Encodable[size];
        Set<Digest> signatures = new HashSet<>();
        MessageDigest dg = MessageDigest.getInstance("SHA-256");

        for (int i = 0; i < size; i++) {
            String name = packages[i];
            PackageInfo info = pm.getPackageInfo(name, PackageManager.GET_SIGNATURES);
            ASN1Encodable[] arr = new ASN1Encodable[2];
            arr[ATTESTATION_PACKAGE_INFO_PACKAGE_NAME_INDEX] =
                    new DEROctetString(name.getBytes(StandardCharsets.UTF_8));
            arr[ATTESTATION_PACKAGE_INFO_VERSION_INDEX] =
                    new ASN1Integer(info.getLongVersionCode());
            packageInfoAA[i] = new DERSequence(arr);

            for (Signature s : info.signatures) {
                signatures.add(new Digest(dg.digest(s.toByteArray())));
            }
        }

        ASN1Encodable[] signaturesAA = new ASN1Encodable[signatures.size()];
        int i = 0;
        for (Digest d : signatures) {
            signaturesAA[i++] = new DEROctetString(d.digest);
        }

        ASN1Encodable[] applicationIdAA = new ASN1Encodable[2];
        applicationIdAA[ATTESTATION_APPLICATION_ID_PACKAGE_INFOS_INDEX] =
                new DERSet(packageInfoAA);
        applicationIdAA[ATTESTATION_APPLICATION_ID_SIGNATURE_DIGESTS_INDEX] =
                new DERSet(signaturesAA);

        return new DEROctetString(new DERSequence(applicationIdAA).getEncoded());
    }

    record Digest(byte[] digest) {
        @Override
        public boolean equals(@Nullable Object o) {
            if (o instanceof Digest d)
                return Arrays.equals(digest, d.digest);
            return false;
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(digest);
        }
    }

    private static KeyPair buildECKeyPair(KeyGenParameters params, byte[] entropy) throws Exception {
        Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME);
        Security.addProvider(new BouncyCastleProvider());
        ECGenParameterSpec spec = new ECGenParameterSpec(params.ecCurveName);
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC", BouncyCastleProvider.PROVIDER_NAME);
        kpg.initialize(spec, getSecureRandom(entropy));
        return kpg.generateKeyPair();
    }

    private static KeyPair buildRSAKeyPair(KeyGenParameters params, byte[] entropy) throws Exception {
        Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME);
        Security.addProvider(new BouncyCastleProvider());
        RSAKeyGenParameterSpec spec = new RSAKeyGenParameterSpec(
                params.keySize, params.rsaPublicExponent);
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA", BouncyCastleProvider.PROVIDER_NAME);
        kpg.initialize(spec, getSecureRandom(entropy));
        return kpg.generateKeyPair();
    }
    private static SecureRandom getSecureRandom(byte[] entropy) {
        SecureRandom secureRandom = new SecureRandom();
        if (entropy != null && entropy.length > 0) {
            secureRandom.setSeed(entropy);
        }
        return secureRandom;
    }
    private static void dlog(String msg) {
        if (DEBUG) Log.d(TAG, msg);
    }

    public static final class GeneratedKeyMaterial {
        public final KeyPair keyPair;
        public final List<Certificate> certificateChain;

        GeneratedKeyMaterial(KeyPair keyPair, List<Certificate> certificateChain) {
            this.keyPair = keyPair;
            this.certificateChain = certificateChain;
        }
    }

    private static boolean hasBytes(byte[] bytes) {
        return bytes != null && bytes.length > 0;
    }

    private static byte[] nonEmptyBytes(byte[] bytes) {
        return hasBytes(bytes) ? bytes : null;
    }

    public static class KeyGenParameters {
        private static final long DEFAULT_CERT_NOT_BEFORE_MS = 0L; // Jan 1 1970
        private static final long DEFAULT_CERT_NOT_AFTER_MS = 2461449600000L; // Jan 1 2048
        private static final X500Name DEFAULT_CERT_SUBJECT =
                new X500Name("CN=Android Keystore Key");

        public int keySize;
        public int algorithm;
        public BigInteger certificateSerial;
        public Date certificateNotBefore;
        public Date certificateNotAfter;
        public X500Name certificateSubject;

        public BigInteger rsaPublicExponent;
        public int ecCurve;
        public String ecCurveName;

        public List<Integer> purpose = new ArrayList<>();
        public List<Integer> digest = new ArrayList<>();

        public byte[] attestationChallenge;
        public byte[] brand;
        public byte[] device;
        public byte[] product;
        public byte[] manufacturer;
        public byte[] model;

        public int securityLevel;

        public KeyGenParameters(KeyParameter[] params) {
            for (KeyParameter kp : params) {
                switch (kp.tag) {
                    case Tag.KEY_SIZE -> keySize = kp.value.getInteger();
                    case Tag.ALGORITHM -> algorithm = kp.value.getAlgorithm();
                    case Tag.CERTIFICATE_SERIAL -> {
                        byte[] serial = kp.value.getBlob();
                        if (hasBytes(serial)) {
                            certificateSerial = new BigInteger(serial);
                        }
                    }
                    case Tag.CERTIFICATE_NOT_BEFORE -> certificateNotBefore = new Date(kp.value.getDateTime());
                    case Tag.CERTIFICATE_NOT_AFTER -> certificateNotAfter = new Date(kp.value.getDateTime());
                    case Tag.CERTIFICATE_SUBJECT -> {
                        byte[] subject = kp.value.getBlob();
                        if (hasBytes(subject)) {
                            certificateSubject = new X500Name(new X500Principal(subject).getName());
                        }
                    }
                    case Tag.RSA_PUBLIC_EXPONENT -> rsaPublicExponent = BigInteger.valueOf(kp.value.getLongInteger());
                    case Tag.EC_CURVE -> {
                        ecCurve = kp.value.getEcCurve();
                        ecCurveName = getEcCurveName(ecCurve);
                    }
                    case Tag.PURPOSE -> {
                        purpose.add(kp.value.getKeyPurpose());
                    }
                    case Tag.DIGEST -> {
                        digest.add(kp.value.getDigest());
                    }
                    case Tag.ATTESTATION_CHALLENGE -> attestationChallenge = kp.value.getBlob();
                    case Tag.ATTESTATION_ID_BRAND -> brand = nonEmptyBytes(kp.value.getBlob());
                    case Tag.ATTESTATION_ID_DEVICE -> device = nonEmptyBytes(kp.value.getBlob());
                    case Tag.ATTESTATION_ID_PRODUCT -> product = nonEmptyBytes(kp.value.getBlob());
                    case Tag.ATTESTATION_ID_MANUFACTURER -> manufacturer = nonEmptyBytes(kp.value.getBlob());
                    case Tag.ATTESTATION_ID_MODEL -> model = nonEmptyBytes(kp.value.getBlob());
                    case Tag.HARDWARE_TYPE -> securityLevel = kp.value.getSecurityLevel();
                }
            }
            applyDefaults();
        }

        public KeyGenParameters(KeyboxKeyParameters params) {
            keySize = params.keySize;
            algorithm = params.algorithm;
            certificateSerial = hasBytes(params.certificateSerial)
                    ? new BigInteger(params.certificateSerial) : null;
            certificateNotBefore = new Date(params.certificateNotBefore);
            certificateNotAfter = params.certificateNotAfter > 0
                    ? new Date(params.certificateNotAfter) : null;
            certificateSubject = hasBytes(params.certificateSubject)
                    ? new X500Name(new X500Principal(params.certificateSubject).getName()) : null;
            rsaPublicExponent = params.rsaPublicExponent > 0
                    ? BigInteger.valueOf(params.rsaPublicExponent) : null;
            ecCurve = params.ecCurve;
            ecCurveName = (params.ecCurveName != null && !params.ecCurveName.isEmpty())
                    ? params.ecCurveName
                    : (ecCurve != 0 ? getEcCurveName(ecCurve) : null);
            if (params.purpose != null) {
                for (int value : params.purpose) {
                    purpose.add(value);
                }
            }
            if (params.digest != null) {
                for (int value : params.digest) {
                    digest.add(value);
                }
            }
            attestationChallenge = params.attestationChallenge;
            brand = nonEmptyBytes(params.brand);
            device = nonEmptyBytes(params.device);
            product = nonEmptyBytes(params.product);
            manufacturer = nonEmptyBytes(params.manufacturer);
            model = nonEmptyBytes(params.model);
            securityLevel = params.securityLevel;
            applyDefaults();
        }

        private void applyDefaults() {
            if (certificateSerial == null) {
                certificateSerial = BigInteger.ONE;
            }
            if (certificateSubject == null) {
                certificateSubject = DEFAULT_CERT_SUBJECT;
            }
            if (certificateNotBefore == null) {
                certificateNotBefore = new Date(DEFAULT_CERT_NOT_BEFORE_MS);
            }
            if (certificateNotAfter == null) {
                certificateNotAfter = new Date(DEFAULT_CERT_NOT_AFTER_MS);
            }
            if (algorithm == Algorithm.RSA) {
                if (keySize <= 0) {
                    keySize = 2048;
                }
                if (rsaPublicExponent == null || rsaPublicExponent.signum() <= 0) {
                    rsaPublicExponent = RSAKeyGenParameterSpec.F4;
                }
            } else if (algorithm == Algorithm.EC) {
                if (ecCurveName == null || ecCurveName.isEmpty()) {
                    ecCurve = getEcCurveForKeySize(keySize);
                    ecCurveName = getEcCurveName(ecCurve);
                }
                if (keySize <= 0) {
                    keySize = getKeySizeForEcCurve(ecCurve);
                }
            }
        }

        private static int getEcCurveForKeySize(int size) {
            return switch (size) {
                case 224 -> EcCurve.P_224;
                case 384 -> EcCurve.P_384;
                case 521 -> EcCurve.P_521;
                default -> EcCurve.P_256;
            };
        }

        private static int getKeySizeForEcCurve(int curve) {
            return switch (curve) {
                case EcCurve.P_224 -> 224;
                case EcCurve.P_384 -> 384;
                case EcCurve.P_521 -> 521;
                default -> 256;
            };
        }

        private static String getEcCurveName(int curve) {
            String res;
            switch (curve) {
                case EcCurve.CURVE_25519 -> res = "CURVE_25519";
                case EcCurve.P_224 -> res = "secp224r1";
                case EcCurve.P_256 -> res = "secp256r1";
                case EcCurve.P_384 -> res = "secp384r1";
                case EcCurve.P_521 -> res = "secp521r1";
                default -> throw new IllegalArgumentException("unknown curve");
            }
            return res;
        }
    }
}
