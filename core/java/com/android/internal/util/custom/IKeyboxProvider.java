/*
 * SPDX-FileCopyrightText: 2024 Paranoid Android
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.internal.util.custom;

/**
 * Interface for keybox providers.
 *
 * This interface defines the methods that a keybox provider must implement
 * to provide access to EC and RSA keys and certificate chains.
 *
 * @hide
 */
public interface IKeyboxProvider {

    /**
     * Checks if a valid keybox is available for at least one supported algorithm.
     *
     * @return true if a valid keybox is available, false otherwise
     * @hide
     */
    boolean hasKeybox();

    /**
     * Checks if a valid EC keybox (private key and certificate chain) is available.
     *
     * @return true if an EC keybox is available, false otherwise
     * @hide
     */
    default boolean hasEcKeybox() {
        String key = getEcPrivateKey();
        String[] chain = getEcCertificateChain();
        return key != null && !key.isEmpty()
                && chain != null && chain.length > 0
                && chain[0] != null && !chain[0].isEmpty();
    }

    /**
     * Checks if a valid RSA keybox (private key and certificate chain) is available.
     *
     * @return true if an RSA keybox is available, false otherwise
     * @hide
     */
    default boolean hasRsaKeybox() {
        String key = getRsaPrivateKey();
        String[] chain = getRsaCertificateChain();
        return key != null && !key.isEmpty()
                && chain != null && chain.length > 0
                && chain[0] != null && !chain[0].isEmpty();
    }

    /**
     * Retrieves the EC private key.
     *
     * @return the EC private key as a String
     * @hide
     */
    String getEcPrivateKey();

    /**
     * Retrieves the RSA private key.
     *
     * @return the RSA private key as a String
     * @hide
     */
    String getRsaPrivateKey();

    /**
     * Retrieves the EC certificate chain.
     *
     * @return an array of Strings representing the EC certificate chain
     * @hide
     */
    String[] getEcCertificateChain();

    /**
     * Retrieves the RSA certificate chain.
     *
     * @return an array of Strings representing the RSA certificate chain
     * @hide
     */
    String[] getRsaCertificateChain();
}
