package com.example.vault;

/** The client's answerer, called by the vault while the client waits on its own call. */
interface IVaultQuestion {
    String answer(String question);
}
