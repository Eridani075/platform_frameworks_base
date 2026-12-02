/*
 * SPDX-FileCopyrightText: 2024 Paranoid Android
 * SPDX-FileCopyrightText: 2026 The uwuAOSP Project
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.internal.util.custom;

import android.app.ActivityThread;
import android.content.Context;
import android.hardware.security.keymint.Algorithm;
import android.provider.Settings;
import android.util.Log;
import android.util.Xml;

import com.android.internal.R;
import org.xmlpull.v1.XmlPullParser;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Manager class for handling keybox providers.
 * @hide
 */
public final class KeyProviderManager {
    private static final String TAG = "KeyProviderManager";

    private static final Object sCacheLock = new Object();
    private static boolean sHasCachedProvider;
    private static String sCachedXml;
    private static IKeyboxProvider sCachedProvider;

    private KeyProviderManager() {}

    public static IKeyboxProvider getProvider() {
        Context context = getApplicationContext();
        if (context == null) {
            Log.e(TAG, "Failed to get application context");
            return new DefaultKeyboxProvider(null, null);
        }

        String xml = readXmlSetting(context);
        synchronized (sCacheLock) {
            if (sHasCachedProvider && Objects.equals(sCachedXml, xml)) {
                return sCachedProvider;
            }
            IKeyboxProvider provider = new DefaultKeyboxProvider(context, xml);
            sCachedXml = xml;
            sCachedProvider = provider;
            sHasCachedProvider = true;
            return provider;
        }
    }

    public static boolean isKeyboxAvailable() {
        return getProvider().hasKeybox();
    }

    public static boolean isKeyboxAvailable(int algorithm) {
        IKeyboxProvider provider = getProvider();
        if (algorithm == Algorithm.EC) {
            return provider.hasEcKeybox();
        }
        if (algorithm == Algorithm.RSA) {
            return provider.hasRsaKeybox();
        }
        return false;
    }

    private static String readXmlSetting(Context ctx) {
        try {
            return Settings.Secure.getString(
                    ctx.getContentResolver(), Settings.Secure.KEYBOX_DATA);
        } catch (Exception e) {
            Log.e(TAG, "Failed to read keybox XML setting", e);
            return null;
        }
    }

    private static Context getApplicationContext() {
        try {
            if (ActivityThread.currentApplication() != null) {
                return ActivityThread.currentApplication().getApplicationContext();
            }
            if (ActivityThread.currentActivityThread() != null) {
                return ActivityThread.currentActivityThread().getSystemContext();
            }
        } catch (Exception e) {
            Log.e(TAG, "Error getting application context", e);
        }
        return null;
    }

    private static class DefaultKeyboxProvider implements IKeyboxProvider {
        private final Map<String, String> keyboxData = new HashMap<>();

        private DefaultKeyboxProvider(Context context, String xml) {
            if (context == null) {
                return;
            }

            if (!loadFromXmlSetting(xml)) {
                loadFromConfigArray(context);
            }
        }

        private boolean loadFromXmlSetting(String xml) {
            try {
                if (xml == null || xml.trim().isEmpty()) return false;

                XmlPullParser p = Xml.newPullParser();
                p.setInput(new StringReader(xml));

                String currentAlg = null;
                int certCount = 0;
                boolean numberOfKeyboxesChecked = false;

                for (int ev = p.next(); ev != XmlPullParser.END_DOCUMENT; ev = p.next()) {
                    if (ev == XmlPullParser.START_TAG) {
                        String tag = p.getName();
                        switch (tag) {
                            case "NumberOfKeyboxes":
                                numberOfKeyboxesChecked = true;
                                try {
                                    int count = Integer.parseInt(p.nextText().trim());
                                    if (count != 1) {
                                        Log.w(TAG, "Invalid NumberOfKeyboxes: " + count);
                                        return false;
                                    }
                                } catch (NumberFormatException e) {
                                    Log.w(TAG, "Failed to parse NumberOfKeyboxes", e);
                                    return false;
                                }
                                break;

                            case "Key":
                                currentAlg = p.getAttributeValue(null, "algorithm");
                                if ("ecdsa".equalsIgnoreCase(currentAlg)) currentAlg = "EC";
                                else if ("rsa".equalsIgnoreCase(currentAlg)) currentAlg = "RSA";
                                else currentAlg = null;
                                certCount = 0;
                                break;

                            case "PrivateKey": {
                                String format = p.getAttributeValue(null, "format");
                                if (!"pem".equalsIgnoreCase(format)) {
                                    Log.w(TAG, "Unsupported PrivateKey format: " + format);
                                    return false;
                                }
                                String text = p.nextText().trim();
                                if (currentAlg != null && !text.isEmpty()) {
                                    keyboxData.put(currentAlg + ".PRIV", text);
                                }
                                break;
                            }

                            case "Certificate": {
                                String format = p.getAttributeValue(null, "format");
                                if (!"pem".equalsIgnoreCase(format)) {
                                    Log.w(TAG, "Unsupported Certificate format: " + format);
                                    return false;
                                }
                                String text = p.nextText().trim();
                                if (currentAlg != null && !text.isEmpty()) {
                                    certCount++;
                                    keyboxData.put(currentAlg + ".CERT_" + certCount, text);
                                }
                                break;
                            }
                        }
                    }
                }

                if (!numberOfKeyboxesChecked) {
                    Log.w(TAG, "Missing <NumberOfKeyboxes> in keybox XML");
                    return false;
                }

                if (!hasKeybox()) {
                    Log.w(TAG, "Failed to load keybox from XML setting");
                    return false;
                }

                Log.i(TAG, "Loaded keybox from XML setting");
                return true;
            } catch (Exception e) {
                Log.e(TAG, "XML keybox load failed", e);
                return false;
            }
        }

        private void loadFromConfigArray(Context ctx) {
            keyboxData.clear();
            String[] entries = ctx.getResources().getStringArray(R.array.config_certifiedKeybox);
            if (entries.length == 0) {
                return;
            }

            for (String entry : entries) {
                String[] parts = entry.split(":", 2);
                if (parts.length == 2 && !parts[0].isEmpty() && !parts[1].isEmpty()) {
                    keyboxData.put(parts[0], parts[1]);
                }
            }

            if (!keyboxData.isEmpty() && !hasKeybox()) {
                Log.w(TAG, "Incomplete keybox provided by overlays");
            }
        }

        @Override
        public boolean hasEcKeybox() {
            return hasNonEmpty("EC.PRIV") && hasNonEmpty("EC.CERT_1");
        }

        @Override
        public boolean hasRsaKeybox() {
            return hasNonEmpty("RSA.PRIV") && hasNonEmpty("RSA.CERT_1");
        }

        @Override
        public boolean hasKeybox() {
            return hasEcKeybox() || hasRsaKeybox();
        }

        private boolean hasNonEmpty(String key) {
            String value = keyboxData.get(key);
            return value != null && !value.isEmpty();
        }

        @Override
        public String getEcPrivateKey() {
            return keyboxData.get("EC.PRIV");
        }

        @Override
        public String getRsaPrivateKey() {
            return keyboxData.get("RSA.PRIV");
        }

        @Override
        public String[] getEcCertificateChain() {
            return getCertificateChain("EC");
        }

        @Override
        public String[] getRsaCertificateChain() {
            return getCertificateChain("RSA");
        }

        private String[] getCertificateChain(String prefix) {
            List<Map.Entry<String, String>> entries = new ArrayList<>();
            for (Map.Entry<String, String> entry : keyboxData.entrySet()) {
                if (entry.getKey().startsWith(prefix + ".CERT_")) {
                    entries.add(entry);
                }
            }
            entries.sort((left, right) -> {
                int leftIndex = Integer.parseInt(left.getKey().substring((prefix + ".CERT_").length()));
                int rightIndex = Integer.parseInt(right.getKey().substring((prefix + ".CERT_").length()));
                return Integer.compare(leftIndex, rightIndex);
            });
            return entries.stream().map(Map.Entry::getValue).toArray(String[]::new);
        }
    }
}
