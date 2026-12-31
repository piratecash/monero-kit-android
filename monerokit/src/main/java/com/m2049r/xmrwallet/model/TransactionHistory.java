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

import java.util.ArrayList;
import java.util.List;
import com.piratecash.monero.MoneroNative;
import androidx.annotation.Keep;

@Keep
public class TransactionHistory {
    static {
        MoneroNative.load();
    }

    private long handle;

    int accountIndex;

    public void setAccountFor(Wallet wallet) {
        if (accountIndex != wallet.getAccountIndex()) {
            this.accountIndex = wallet.getAccountIndex();
            refreshWithNotes(wallet);
        }
    }

    public TransactionHistory(long handle, int accountIndex) {
        this.handle = handle;
        this.accountIndex = accountIndex;
    }

    // Stands in while the wallet closes: the native getCount() does not check for a null handle.
    static TransactionHistory detached(int accountIndex) {
        return new TransactionHistory(0, accountIndex) {
            @Override
            public int getCount() {
                return 0;
            }
        };
    }

    private static List<TransactionInfo> withNotes(List<TransactionInfo> transactions, Wallet wallet) {
        for (TransactionInfo info : transactions) {
            info.notes = wallet.getUserNote(info.hash);
        }
        return transactions;
    }

    public native int getCount(); // over all accounts/subaddresses

    //private native long getTransactionByIndexJ(int i);

    //private native long getTransactionByIdJ(String id);

    public List<TransactionInfo> getAll() {
        return transactions;
    }

    private volatile List<TransactionInfo> transactions = new ArrayList<>();

    // A refresh refused by a closing wallet keeps the list it already had.
    public void refreshWithNotes(Wallet wallet) {
        wallet.refreshNativeExclusive(() -> transactions = withNotes(refreshJ(accountIndex), wallet));
    }

    private native List<TransactionInfo> refreshJ(int accountIndex);
}
