package com.ngo.pdfreader;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;

/** Minimal FileProvider replacement (no androidx): serves files from
 *  getCacheDir()/shared/ as content://com.ngo.pdfreader.fileprovider/shared/<name>
 *  so ACTION_SEND can hand a PDF to another app without a file:// URI. */
public class ShareProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) {
        String n = uri.getLastPathSegment();
        if (n != null && n.endsWith(".pdf")) return "application/pdf";
        if (n != null && n.endsWith(".apk")) return "application/vnd.android.package-archive";
        return "application/octet-stream";
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (name == null) throw new FileNotFoundException("no name");
        name = name.replace('/', '_').replace('\\', '_');
        File dir = new File(getContext().getCacheDir(), "shared");
        File file = new File(dir, name);
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Cursor query(Uri uri, String[] p, String s, String[] a, String o) { return null; }
    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
