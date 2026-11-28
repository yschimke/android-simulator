package com.example.multi;

import com.example.multi.Note;

/** The :remote process's service, as the main process calls it. */
interface IRemote {
    String processName();
    int pid();
    int counter();
    /** Changes [note] where it arrives (an `in` argument: across processes the caller keeps its own). */
    Note edit(in Note note);
    /** The lines in the shared files directory's log, as this process reads them. */
    String readLog();
}
