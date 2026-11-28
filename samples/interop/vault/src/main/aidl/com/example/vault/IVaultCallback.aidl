package com.example.vault;

/** The client's callback, called by the vault. */
oneway interface IVaultCallback {
    void onPong(String text);
}
