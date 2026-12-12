package com.lunaexplorer.app.storage.pdfworker;

import android.os.ParcelFileDescriptor;
import android.os.Bundle;
import com.lunaexplorer.app.storage.pdfworker.IPdfWorkerSession;

interface IPdfWorker {
    @nullable IPdfWorkerSession open(int kind, in @nullable ParcelFileDescriptor source, @nullable String password,
        IBinder owner, out Bundle failure);
}
