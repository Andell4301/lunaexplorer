package com.lunaexplorer.app.storage.pdfworker;

import android.os.ParcelFileDescriptor;

oneway interface IPdfWorkerSession {
    void request(int command, in ParcelFileDescriptor socket, in @nullable ParcelFileDescriptor resource);
    void close();
}
