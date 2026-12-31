/*
 * Copyright (c) 2017 m2049r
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

package com.m2049r.xmrwallet.model;

import static com.m2049r.xmrwallet.model.NetworkType.NetworkType_Mainnet;

import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.google.common.net.HostAndPort;
import com.m2049r.xmrwallet.data.Node;
import com.m2049r.xmrwallet.util.RestoreHeight;

import java.io.File;
import java.io.FilenameFilter;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

import com.piratecash.monero.log.MoneroLog;
import com.piratecash.monero.MoneroNative;
import androidx.annotation.Keep;

@Keep
public class WalletManager {
    private static final String TAG = "MoneroKit:Wallet";


    private final NetworkType networkType = NetworkType_Mainnet;

    static {
        MoneroNative.load();
    }

    // no need to keep a reference to the REAL WalletManager (we get it every tvTime we need it)
    private static WalletManager Instance = null;

    public static synchronized WalletManager getInstance() {
        if (WalletManager.Instance == null) {
            WalletManager.Instance = new WalletManager();
        }

        return WalletManager.Instance;
    }

    public String addressPrefix() {
        return addressPrefix(getNetworkType());
    }

    static public String addressPrefix(NetworkType networkType) {
        switch (networkType) {
            case NetworkType_Testnet:
                return "9A-";
            case NetworkType_Mainnet:
                return "4-";
            case NetworkType_Stagenet:
                return "5-";
            default:
                throw new IllegalStateException("Unsupported Network: " + networkType);
        }
    }

    private volatile Wallet managedWallet = null;

    @Nullable
    public Wallet getWallet() {
        return managedWallet;
    }

    private synchronized void manageWallet(Wallet wallet) {
        MoneroLog.d(TAG, "Managing %s", wallet.getName());
        managedWallet = wallet;
    }

    private synchronized boolean unmanageWalletIfCurrent(Wallet wallet) {
        if (managedWallet != wallet) return false;
        MoneroLog.d(TAG, "Unmanaging %s", wallet.getName());
        managedWallet = null;
        return true;
    }

    private synchronized void restoreManagedWalletIfEmpty(Wallet wallet) {
        if (managedWallet == null) manageWallet(wallet);
    }

    /**
     * Clears the managed wallet reference by identity only, without touching the
     * native wallet (no {@code getName()} or other native call). Used after a
     * {@code storeSafe()} SIGSEGV, where the wallet's native state is undefined
     * and must not be dereferenced.
     */
    public synchronized void clearManagedWalletIfCurrent(Wallet expected) {
        if (managedWallet == expected) {
            managedWallet = null;
        }
    }

    public Wallet createWallet(File aFile, String password, String language, long height) {
        long walletHandle = createWalletJ(aFile.getAbsolutePath(), password, language, getNetworkType().getValue());
        Wallet wallet = new Wallet(walletHandle);
        manageWallet(wallet);
        if (wallet.getStatus().isOk() && (wallet.getNetworkType() == NetworkType_Mainnet)) {
            // (Re-)Estimate restore height based on what we know
            final long oldHeight = wallet.getRestoreHeight();
            // Go back 4 days if we don't have a precise restore height
            Calendar restoreDate = Calendar.getInstance();
            restoreDate.add(Calendar.DAY_OF_MONTH, -4);
            final long restoreHeight =
                    (height > -1) ? height : RestoreHeight.getInstance().getHeight(restoreDate.getTime());
            wallet.setRestoreHeight(restoreHeight);
            MoneroLog.d(TAG, "Changed Restore Height from %d to %d", oldHeight, wallet.getRestoreHeight());
            wallet.setPassword(password); // this rewrites the keys file (which contains the restore height)
        } else
            MoneroLog.e(TAG, wallet.getStatus().toString());
        return wallet;
    }

    private native long createWalletJ(String path, String password, String language, int networkType);

    public Wallet openAccount(String path, int accountIndex, String password) {
        long walletHandle = openWalletJ(path, password, getNetworkType().getValue());
        Wallet wallet = new Wallet(walletHandle, accountIndex);
        wallet.recordOpenResult();
        manageWallet(wallet);
        return wallet;
    }

    public Wallet openWallet(String path, String password) {
        return openAccount(path, 0, password);
    }

    private native long openWalletJ(String path, String password, int networkType);

    /** Regtest has other fork heights, and wallet2 refuses such a node. Applies to wallets opened afterwards. */
    @VisibleForTesting
    public native void allowMismatchedDaemonVersion(boolean allow);

    public Wallet recoveryWallet(File aFile, String password,
                                 String mnemonic, String offset,
                                 long restoreHeight) {
        long walletHandle = recoveryWalletJ(aFile.getAbsolutePath(), password,
                mnemonic, offset,
                getNetworkType().getValue(), restoreHeight);
        Wallet wallet = new Wallet(walletHandle);
        manageWallet(wallet);
        return wallet;
    }

    private native long recoveryWalletJ(String path, String password,
                                        String mnemonic, String offset,
                                        int networkType, long restoreHeight);

    public Wallet createWalletWithKeys(File aFile, String password, String language, long restoreHeight,
                                       String addressString, String viewKeyString, String spendKeyString) {
        long walletHandle = createWalletFromKeysJ(aFile.getAbsolutePath(), password,
                language, getNetworkType().getValue(), restoreHeight,
                addressString, viewKeyString, spendKeyString);
        Wallet wallet = new Wallet(walletHandle);
        manageWallet(wallet);
        return wallet;
    }

    private native long createWalletFromKeysJ(String path, String password,
                                              String language,
                                              int networkType,
                                              long restoreHeight,
                                              String addressString,
                                              String viewKeyString,
                                              String spendKeyString);

    public Wallet createWalletFromDevice(File aFile, String password, long restoreHeight,
                                         Wallet.Device device) {
        final String lookahead = device.getAccountLookahead() + ":" + device.getSubaddressLookahead();
        MoneroLog.d(TAG, "Creating from %s with %s lookahead", device, lookahead);
        long walletHandle = createWalletFromDeviceJ(aFile.getAbsolutePath(), password,
                getNetworkType().getValue(), device.name(), restoreHeight,
                lookahead);
        Wallet wallet = new Wallet(walletHandle);
        manageWallet(wallet);
        return wallet;
    }

    private native long createWalletFromDeviceJ(String path, String password,
                                                int networkType,
                                                String deviceName,
                                                long restoreHeight,
                                                String subaddressLookahead);


    private native boolean closeNativeJ(Wallet wallet, boolean store);

    private boolean closeStoringIfOpened(Wallet wallet, boolean store) {
        return closeNativeJ(wallet, store && !wallet.isOpenFailed());
    }

    public boolean closeJ(Wallet wallet, boolean store) {
        boolean closed = wallet.closeNative(() -> closeStoringIfOpened(wallet, store));
        if (closed) clearManagedWalletIfCurrent(wallet);
        return closed;
    }

    public boolean close(Wallet wallet, boolean store) {
        return wallet.closeNative(() -> closeManagedWallet(wallet, store));
    }

    private boolean closeManagedWallet(Wallet wallet, boolean store) {
        boolean unmanaged = unmanageWalletIfCurrent(wallet);
        if (!unmanaged) {
            MoneroLog.e(TAG, "Could not unmanage wallet");
        }
        boolean closed = false;
        try {
            closed = closeStoringIfOpened(wallet, store);
            return closed;
        } finally {
            if (!closed && unmanaged) restoreManagedWalletIfEmpty(wallet);
        }
    }

    public boolean close(Wallet wallet) {
        return close(wallet, false);
    }

    public boolean walletExists(File aFile) {
        return walletExists(aFile.getAbsolutePath());
    }

    public native boolean walletExists(String path);

    public native boolean verifyWalletPassword(String keys_file_name, String password, boolean watch_only);

    public boolean verifyWalletPasswordOnly(String keys_file_name, String password) {
        return queryWalletDeviceJ(keys_file_name, password) >= 0;
    }

    public Wallet.Device queryWalletDevice(String keys_file_name, String password) {
        int index = queryWalletDeviceJ(keys_file_name, password) + 1; // mapping is monero+1=android
        Wallet.Device[] devices = Wallet.Device.values();
        return index >= 0 && index < devices.length ? devices[index] : Wallet.Device.Undefined;
    }

    private native int queryWalletDeviceJ(String keys_file_name, String password);

    //public native List<String> findWallets(String path); // this does not work - some error in boost

    public class WalletInfo implements Comparable<WalletInfo> {
        final private File path;
        final private String name;

        public WalletInfo(File wallet) {
            path = wallet.getParentFile();
            name = wallet.getName();
        }

        @Override
        public int compareTo(WalletInfo another) {
            return name.toLowerCase().compareTo(another.name.toLowerCase());
        }

        public File getPath() {
            return this.path;
        }

        public String getName() {
            return this.name;
        }
    }

    public List<WalletInfo> findWallets(File path) {
        List<WalletInfo> wallets = new ArrayList<>();
        MoneroLog.d(TAG, "Scanning: %s", path.getAbsolutePath());
        File[] found = path.listFiles(new FilenameFilter() {
            public boolean accept(File dir, String filename) {
                return filename.endsWith(".keys");
            }
        });
        for (int i = 0; i < found.length; i++) {
            String filename = found[i].getName();
            File f = new File(found[i].getParent(), filename.substring(0, filename.length() - 5)); // 5 is length of ".keys"+1
            wallets.add(new WalletInfo(f));
        }
        return wallets;
    }

//TODO virtual bool checkPayment(const std::string &address, const std::string &txid, const std::string &txkey, const std::string &daemon_address, uint64_t &received, uint64_t &height, std::string &error) const = 0;

    private String daemonAddress = null;
    private String daemonRpcAddress = null;

    public NetworkType getNetworkType() {
        return networkType;
    }

    // this should not be called on the main thread as it connects to the node (and takes a long time)
    public void setDaemon(Node node) {
        if (node != null) {
            this.daemonAddress = node.getAddress();
            this.daemonRpcAddress = HostAndPort.fromParts(node.getHost(), node.getRpcPort()).toString();
            if (networkType != node.getNetworkType())
                throw new IllegalArgumentException("network type does not match");
            this.daemonUsername = node.getUsername();
            this.daemonPassword = node.getPassword();
            setDaemonAddressJ(daemonAddress);
        } else {
            this.daemonAddress = null;
            this.daemonRpcAddress = null;
            this.daemonUsername = "";
            this.daemonPassword = "";
            //setDaemonAddressJ(""); // don't disconnect as monero code blocks for many seconds!
            //TODO: need to do something about that later
        }
    }

    public String getDaemonAddress() {
        if (daemonAddress == null) {
            throw new IllegalStateException("use setDaemon() to initialise daemon and net first!");
        }
        return this.daemonAddress;
    }

    public String getDaemonRpcAddress() {
        if (daemonRpcAddress == null) {
            throw new IllegalStateException("use setDaemon() to initialise daemon and net first!");
        }
        return this.daemonRpcAddress;
    }

    private native void setDaemonAddressJ(String address);

    private String daemonUsername = "";

    public String getDaemonUsername() {
        return daemonUsername;
    }

    private String daemonPassword = "";

    public String getDaemonPassword() {
        return daemonPassword;
    }

    public native int getDaemonVersion();

    public native long getBlockchainHeight();

    public native long getBlockchainTargetHeight();

    public native long getNetworkDifficulty();

    public native double getMiningHashRate();

    public native long getBlockTarget();

    public native boolean isMining();

    public native boolean startMining(String address, boolean background_mining, boolean ignore_battery);

    public native boolean stopMining();

    public native String resolveOpenAlias(String address, boolean dnssec_valid);

    public native boolean setProxy(String address);

//TODO static std::tuple<bool, std::string, std::string, std::string, std::string> checkUpdates(const std::string &software, const std::string &subdir);

    static public native void initLogger(String argv0, String defaultLogBaseName);

    //TODO: maybe put these in an enum like in monero core - but why?
    static public int LOGLEVEL_SILENT = -1;
    static public int LOGLEVEL_WARN = 0;
    static public int LOGLEVEL_INFO = 1;
    static public int LOGLEVEL_DEBUG = 2;
    static public int LOGLEVEL_TRACE = 3;
    static public int LOGLEVEL_MAX = 4;

    static public native void setLogLevel(int level);

    static public native void logDebug(String category, String message);

    static public native void logInfo(String category, String message);

    static public native void logWarning(String category, String message);

    static public native void logError(String category, String message);

    static public native String moneroVersion();
}
