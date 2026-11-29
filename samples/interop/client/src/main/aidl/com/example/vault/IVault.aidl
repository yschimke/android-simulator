package com.example.vault;

import com.example.vault.IVaultCallback;
import com.example.vault.IVaultQuestion;

/** What com.example.client calls on the vault's bound service, from its own process. */
interface IVault {
    int add(int a, int b);
    String echo(String text);
    void put(String key, in Bundle value);
    Bundle get(String key);
    int callingUid();
    String callingPackage();
    /** A binder inside a call: the vault calls [callback] back with [text]. */
    void ping(IVaultCallback callback, String text);
    /** The vault asks [question] back, synchronously, before it answers. */
    String ask(IVaultQuestion question);
    /** As ask, with a question that itself calls the vault back (re-entrant). */
    String askAgain(IVaultQuestion question);
    /** A file of the vault's, opened for the caller to read. */
    ParcelFileDescriptor openReport();
    /** Writes "written by vault" into [target], which the caller opened, and closes it. */
    void writeInto(in ParcelFileDescriptor target);

    /** A pipe's read end the vault is still writing into, a chunk at a time, and then closes. */
    ParcelFileDescriptor streamReport();

    /** A pipe's write end; the vault reads the other end until it closes. */
    ParcelFileDescriptor openSink();

    /** What the vault read from openSink()'s pipe, once its writer closed; waits up to 5s. */
    String sinkText();
    /** Registers or unregisters [callback] in a RemoteCallbackList: how many are registered. */
    int listen(IVaultCallback callback, boolean on);
}
