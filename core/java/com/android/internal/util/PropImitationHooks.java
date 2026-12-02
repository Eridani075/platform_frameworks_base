/*
 * Copyright (C) 2022-2024 Paranoid Android
 *           (C) 2023 ArrowOS
 *           (C) 2023 The LibreMobileOS Foundation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.internal.util;

import android.app.ActivityTaskManager;
import android.app.Application;
import android.app.TaskStackListener;
import android.content.ComponentName;
import android.content.Context;
import android.content.res.Resources;
import android.os.Build;
import android.os.Binder;
import android.os.Environment;
import android.os.Process;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import com.android.internal.R;
import com.android.internal.util.custom.KeyProviderManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import sun.misc.Unsafe;

/**
 * @hide
 */
public class PropImitationHooks {

    private static final String TAG = "PropImitationHooks";
    private static final boolean DEBUG = Log.isLoggable(TAG, Log.DEBUG);

    private static final Boolean sDisableGmsProps = SystemProperties.getBoolean(
            "persist.sys.pihooks.disable.gms_props", false);

    private static final Boolean sDisableKeyAttestationBlock = SystemProperties.getBoolean(
            "persist.sys.pihooks.disable.gms_key_attestation_block", false);
    private static final String DATA_FILE = "gms_certified_props.json";

    private static final String PACKAGE_ARCORE = "com.google.ar.core";
    private static final String PACKAGE_FINSKY = "com.android.vending";
    private static final String PACKAGE_GMS = "com.google.android.gms";
    private static final String PROCESS_GMS_UNSTABLE = PACKAGE_GMS + ".unstable";
    private static final String PACKAGE_NETFLIX = "com.netflix.mediaclient";
    private static final String PACKAGE_GPHOTOS = "com.google.android.apps.photos";

    private static final ComponentName GMS_ADD_ACCOUNT_ACTIVITY = ComponentName.unflattenFromString(
            "com.google.android.gms/.auth.uiflows.minutemaid.MinuteMaidActivity");

    private static final String FEATURE_NEXUS_PRELOAD =
            "com.google.android.apps.photos.NEXUS_PRELOAD";

    private static final Map<String, String> sPixelOneProps = Map.of(
        "PRODUCT", "sailfish",
        "DEVICE", "sailfish",
        "MANUFACTURER", "Google",
        "BRAND", "google",
        "MODEL", "Pixel",
        "FINGERPRINT", "google/sailfish/sailfish:10/QP1A.191005.007.A3/5972272:user/release-keys"
    );

    private static final Set<String> sPixelFeatures = Set.of(
        "PIXEL_2017_EXPERIENCE",
        "PIXEL_2017_PRELOAD",
        "PIXEL_2018_EXPERIENCE",
        "PIXEL_2018_PRELOAD",
        "PIXEL_2019_EXPERIENCE",
        "PIXEL_2019_MIDYEAR_EXPERIENCE",
        "PIXEL_2019_MIDYEAR_PRELOAD",
        "PIXEL_2019_PRELOAD",
        "PIXEL_2020_EXPERIENCE",
        "PIXEL_2020_MIDYEAR_EXPERIENCE",
        "PIXEL_2021_MIDYEAR_EXPERIENCE"
    );

    private static final Set<String> sTensorFeatures = Set.of(
        "PIXEL_2021_EXPERIENCE",
        "PIXEL_2022_EXPERIENCE",
        "PIXEL_2022_MIDYEAR_EXPERIENCE",
        "PIXEL_2023_EXPERIENCE",
        "PIXEL_2023_MIDYEAR_EXPERIENCE",
        "PIXEL_2024_EXPERIENCE",
        "PIXEL_2024_MIDYEAR_EXPERIENCE",
        "PIXEL_2025_EXPERIENCE",
        "PIXEL_2025_MIDYEAR_EXPERIENCE"
    );

    private static volatile String sStockFp, sNetflixModel;

    private static volatile String sProcessName;
    private static volatile boolean sIsGms, sIsFinsky, sIsPhotos;

    public static void setProps(Context context) {
        final String packageName = context.getPackageName();
        final String processName = Application.getProcessName();

        if (TextUtils.isEmpty(packageName) || TextUtils.isEmpty(processName)) {
            Log.e(TAG, "Null package or process name");
            return;
        }

        final Resources res = context.getResources();
        if (res == null) {
            Log.e(TAG, "Null resources");
            return;
        }

        sStockFp = res.getString(R.string.config_stockFingerprint);
        sNetflixModel = res.getString(R.string.config_netflixSpoofModel);

        sProcessName = processName;
        sIsGms = packageName.equals(PACKAGE_GMS) && processName.equals(PROCESS_GMS_UNSTABLE);
        sIsFinsky = packageName.equals(PACKAGE_FINSKY);
        sIsPhotos = packageName.equals(PACKAGE_GPHOTOS);

        /* Set Certified Properties for GMSCore
         * Set Stock Fingerprint for ARCore
         * Set custom model for Netflix
         * Set Pixel XL for Google Photos
         */
        if (sIsGms || sIsFinsky) {
            if (!android.os.Process.isIsolated()) {
                setPlayIntegrityProps(context);
            } else {
                dlog("Not setting Play Integrity props in isolated process");
            }
        } else if (!sStockFp.isEmpty() && packageName.equals(PACKAGE_ARCORE)) {
            dlog("Setting stock fingerprint for: " + packageName);
            setPropValue("FINGERPRINT", sStockFp);
        } else if (sIsPhotos) {
            dlog("Spoofing Pixel 1 for Google Photos");
            sPixelOneProps.forEach((PropImitationHooks::setPropValue));
        } else if (!sNetflixModel.isEmpty() && packageName.equals(PACKAGE_NETFLIX)) {
            dlog("Setting model to " + sNetflixModel + " for Netflix");
            setPropValue("MODEL", sNetflixModel);
        }
    }

    private static boolean isIgnoredPifKey(String key) {
        return key.regionMatches(true, 0, "spoof", 0, 5)
                || key.startsWith("*")
                || key.startsWith("//")
                || "DEBUG".equals(key)
                || "VERBOSE_LOGS".equals(key);
    }

    private static Field resolveBuildField(String key) throws NoSuchFieldException {
        String fieldName = key;
        if (fieldName.startsWith("Build.")) {
            fieldName = fieldName.substring("Build.".length());
        }
        if (fieldName.startsWith("VERSION.")) {
            String versionKey = fieldName.substring("VERSION.".length());
            if ("FIRST_API_LEVEL".equals(versionKey)) {
                versionKey = "DEVICE_INITIAL_SDK_INT";
            }
            return Build.VERSION.class.getDeclaredField(versionKey);
        }
        if ("FIRST_API_LEVEL".equals(fieldName)) {
            return Build.VERSION.class.getDeclaredField("DEVICE_INITIAL_SDK_INT");
        }
        try {
            return Build.class.getDeclaredField(fieldName);
        } catch (NoSuchFieldException e) {
            return Build.VERSION.class.getDeclaredField(fieldName);
        }
    }

    private static Object parseFieldValue(Field field, String value) {
        Class<?> type = field.getType();
        if (type == String.class) {
            return value;
        } else if (type == Integer.TYPE) {
            return Integer.parseInt(value);
        } else if (type == Long.TYPE) {
            return Long.parseLong(value);
        } else if (type == Boolean.TYPE) {
            return Boolean.parseBoolean(value);
        }
        return null;
    }

    private static final class UnsafeFieldWriter {
        private static final Unsafe sUnsafe;
        private static final Method sFieldGetOffset;
        private static final Method sPutObjectVolatile;
        private static final Method sPutIntVolatile;
        private static final Method sPutLongVolatile;
        private static final Method sFullFence;

        static {
            Unsafe unsafe = null;
            Method fieldGetOffset = null;
            Method putObjectVolatile = null;
            Method putIntVolatile = null;
            Method putLongVolatile = null;
            Method fullFence = null;
            try {
                unsafe = Unsafe.getUnsafe();
                fieldGetOffset = Field.class.getMethod("getOffset");
                Class<Unsafe> unsafeClass = Unsafe.class;
                putObjectVolatile = unsafeClass.getMethod(
                        "putObjectVolatile", Object.class, long.class, Object.class);
                putIntVolatile = unsafeClass.getMethod(
                        "putIntVolatile", Object.class, long.class, int.class);
                putLongVolatile = unsafeClass.getMethod(
                        "putLongVolatile", Object.class, long.class, long.class);
                fullFence = unsafeClass.getMethod("fullFence");
            } catch (Throwable t) {
                Log.w(TAG, "Failed to initialize sun.misc.Unsafe; falling back to reflection", t);
                unsafe = null;
            }
            sUnsafe = unsafe;
            sFieldGetOffset = fieldGetOffset;
            sPutObjectVolatile = putObjectVolatile;
            sPutIntVolatile = putIntVolatile;
            sPutLongVolatile = putLongVolatile;
            sFullFence = fullFence;
        }

        static boolean setStaticField(Field field, Object parsedValue) throws Exception {
            if (sUnsafe == null) {
                return false;
            }
            Class<?> declaringClass = field.getDeclaringClass();
            Class.forName(declaringClass.getName(), true, declaringClass.getClassLoader());
            long offset = ((Integer) sFieldGetOffset.invoke(field)).longValue();
            Class<?> type = field.getType();
            if (type == Integer.TYPE) {
                sPutIntVolatile.invoke(sUnsafe, declaringClass, offset, (Integer) parsedValue);
            } else if (type == Long.TYPE) {
                sPutLongVolatile.invoke(sUnsafe, declaringClass, offset, (Long) parsedValue);
            } else if (type == Boolean.TYPE) {
                sUnsafe.putBoolean(declaringClass, offset, (Boolean) parsedValue);
                sFullFence.invoke(sUnsafe);
            } else {
                sPutObjectVolatile.invoke(sUnsafe, declaringClass, offset, parsedValue);
            }
            return true;
        }
    }

    private static void setPropValue(String key, String value) {
        if (TextUtils.isEmpty(key) || TextUtils.isEmpty(value)) {
            dlog("Skipping empty prop key or value: " + key);
            return;
        }
        if (isIgnoredPifKey(key)) {
            dlog("Skipping non-Build PIF key: " + key);
            return;
        }
        try {
            Field field = resolveBuildField(key);
            if (!Modifier.isStatic(field.getModifiers())) {
                Log.w(TAG, "Skipping non-static field for prop " + key);
                return;
            }
            Object parsedValue = parseFieldValue(field, value);
            if (parsedValue == null) {
                Log.w(TAG, "Unsupported field type " + field.getType().getName()
                        + " for prop " + key);
                return;
            }
            dlog("Setting prop " + key + " to " + parsedValue);
            if (!UnsafeFieldWriter.setStaticField(field, parsedValue)) {
                field.setAccessible(true);
                try {
                    field.set(null, parsedValue);
                } finally {
                    field.setAccessible(false);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to set prop " + key, e);
        }
    }

    private static boolean hasValidBuildField(String key, String value) {
        if (TextUtils.isEmpty(key) || TextUtils.isEmpty(value) || isIgnoredPifKey(key)) {
            return false;
        }
        try {
            Field field = resolveBuildField(key);
            return Modifier.isStatic(field.getModifiers())
                    && parseFieldValue(field, value) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static Map<String, String> parseCertifiedPropsJson(String rawJson, String source) {
        if (TextUtils.isEmpty(rawJson)) {
            return null;
        }
        try {
            JSONObject parsedProps = new JSONObject(rawJson);
            Map<String, String> props = new LinkedHashMap<>();
            boolean hasValidProp = false;
            Iterator<String> keys = parsedProps.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (parsedProps.isNull(key)) {
                    continue;
                }
                Object rawValue = parsedProps.opt(key);
                if (rawValue == null || rawValue instanceof JSONObject
                        || rawValue instanceof JSONArray) {
                    continue;
                }
                String value = String.valueOf(rawValue);
                props.put(key, value);
                if (!hasValidProp && hasValidBuildField(key, value)) {
                    hasValidProp = true;
                }
            }
            if (hasValidProp) {
                dlog("Parsed certified props from " + source);
                return props;
            }
            Log.w(TAG, "Ignoring " + source + " with no valid Build properties");
        } catch (JSONException e) {
            Log.e(TAG, "Error parsing JSON data from " + source, e);
        }
        return null;
    }

    private static Map<String, String> loadCertifiedProps(Context context) {
        Map<String, String> props = parseCertifiedPropsJson(
                Settings.Secure.getString(context.getContentResolver(), Settings.Secure.PIF_DATA),
                Settings.Secure.PIF_DATA);
        if (props != null) {
            return props;
        }

        props = parseCertifiedPropsJson(
                Settings.Secure.getString(context.getContentResolver(), Settings.Secure.FETCHED_PIF),
                Settings.Secure.FETCHED_PIF);
        if (props != null) {
            return props;
        }

        dlog("Parsing props locally as fallback");
        Map<String, String> fallbackProps = new LinkedHashMap<>();
        String[] entries = context.getResources().getStringArray(
                R.array.config_certifiedBuildProperties);
        for (String entry : entries) {
            // Each entry must be of the format FIELD:value
            final String[] fieldAndProp = entry.split(":", 2);
            if (fieldAndProp.length != 2) {
                Log.e(TAG, "Invalid entry in certified props: " + entry);
                continue;
            }
            fallbackProps.put(fieldAndProp[0], fieldAndProp[1]);
        }
        return fallbackProps;
    }

    private static void setPlayIntegrityProps(Context context) {
        if (sDisableGmsProps) {
            dlog("GMS prop imitation is disabled by user");
            return;
        }

        // Guard: isolated processes cannot access content providers (Settings.*).
        if (android.os.Process.isIsolated()) {
            dlog("Skipping setPlayIntegrityProps in isolated process");
            return;
        }

        final Map<String, String> certifiedProps = loadCertifiedProps(context);
        if (certifiedProps.isEmpty()) {
            dlog("Certified props are not set");
            return;
        }

        if (!sIsGms) {
            dlog("Spoofing build for Finsky");
            setCertifiedProps(certifiedProps);
            return;
        }

        final boolean was = isGmsAddAccountActivityOnTop();
        final TaskStackListener taskStackListener = new TaskStackListener() {
            @Override
            public void onTaskStackChanged() {
                final boolean is = isGmsAddAccountActivityOnTop();
                if (is ^ was) {
                    dlog("GmsAddAccountActivityOnTop is:" + is + " was:" + was +
                            ", killing myself!"); // process will restart automatically later
                    Process.killProcess(Process.myPid());
                }
            }
        };

        if (!was) {
            dlog("Spoofing build for GMS");
            setCertifiedProps(certifiedProps);
        } else {
            dlog("Skip spoofing build for GMS, because GmsAddAccountActivityOnTop");
        }

        try {
            ActivityTaskManager.getService().registerTaskStackListener(taskStackListener);
        } catch (Exception e) {
            Log.e(TAG, "Failed to register task stack listener!", e);
        }
    }

    private static void setCertifiedProps(Map<String, String> certifiedProps) {
        certifiedProps.forEach(PropImitationHooks::setPropValue);
    }

    private static String readFromFile(File file) {
        StringBuilder content = new StringBuilder();

        if (file.exists()) {
            try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
                String line;

                while ((line = reader.readLine()) != null) {
                    content.append(line);
                }
            } catch (IOException e) {
                Log.e(TAG, "Error reading from file", e);
            }
        }
        return content.toString();
    }

    private static boolean isGmsAddAccountActivityOnTop() {
        try {
            final ActivityTaskManager.RootTaskInfo focusedTask =
                    ActivityTaskManager.getService().getFocusedRootTaskInfo();
            return focusedTask != null && focusedTask.topActivity != null
                    && focusedTask.topActivity.equals(GMS_ADD_ACCOUNT_ACTIVITY);
        } catch (Exception e) {
            Log.e(TAG, "Unable to get top activity!", e);
        }
        return false;
    }

    public static boolean shouldBypassTaskPermission(Context context) {
        if (sDisableGmsProps) {
            return false;
        }

        // GMS doesn't have MANAGE_ACTIVITY_TASKS permission
        final int callingUid = Binder.getCallingUid();
        final int gmsUid;
        final long ident = Binder.clearCallingIdentity();
        try {
            gmsUid = context.getPackageManager().getPackageUidAsUser(
                    PACKAGE_GMS, UserHandle.USER_SYSTEM);
            dlog("shouldBypassTaskPermission: gmsUid:" + gmsUid + " callingUid:" + callingUid);
        } catch (Exception e) {
            Log.e(TAG, "shouldBypassTaskPermission: unable to get gms uid", e);
            return false;
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
        return gmsUid == callingUid;
    }

    private static boolean isCallerPlayIntegrity() {
        return Arrays.stream(Thread.currentThread().getStackTrace())
                .map(StackTraceElement::getClassName)
                .anyMatch(name -> name.toLowerCase(Locale.US).contains("droidguard"));
    }

    public static void onEngineGetCertificateChain() {
        if (sDisableKeyAttestationBlock) {
            dlog("Key attestation blocking is disabled by user");
            return;
        }

        // If a keybox is found, don't block key attestation
        if (KeyProviderManager.isKeyboxAvailable()) {
            dlog("Key attestation blocking is disabled because a keybox is defined to spoof");
            return;
        }

        // Check stack for Play Integrity
        if (isCallerPlayIntegrity()) {
            dlog("Blocked key attestation for play integrity");
            throw new UnsupportedOperationException();
        }
    }

    public static boolean hasSystemFeature(String name, boolean has) {
        if (sIsPhotos) {
            if (has && (sPixelFeatures.stream().anyMatch(name::contains)
                    || sTensorFeatures.stream().anyMatch(name::contains))) {
                dlog("Blocked system feature " + name + " for Google Photos");
                has = false;
            } else if (!has && name.equalsIgnoreCase(FEATURE_NEXUS_PRELOAD)) {
                dlog("Enabled system feature " + name + " for Google Photos");
                has = true;
            }
        }
        return has;
    }

    public static void dlog(String msg) {
        if (DEBUG) Log.d(TAG, "[" + sProcessName + "] " + msg);
    }
}
