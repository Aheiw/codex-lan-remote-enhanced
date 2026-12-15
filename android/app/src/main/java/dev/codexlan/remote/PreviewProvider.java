package dev.codexlan.remote;

import android.content.*;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.*;

/** Temporary URI grants for downloaded previews and a camera capture target. */
public final class PreviewProvider extends ContentProvider {
    public boolean onCreate(){return true;}
    static Uri cameraUri(Context context, String name) {
        return new Uri.Builder().scheme("content").authority(context.getPackageName()+".previews")
            .appendPath("camera").appendPath(name).build();
    }
    private File file(Uri uri, boolean write) throws FileNotFoundException {
        String name=uri.getLastPathSegment();
        if(name==null||name.contains("/")||name.contains("\\"))throw new FileNotFoundException();
        boolean camera=uri.getPathSegments().size()==2&&"camera".equals(uri.getPathSegments().get(0));
        if(write&&!camera)throw new FileNotFoundException();
        File root=new File(getContext().getCacheDir(),camera?"camera":"previews");
        if(camera&&!root.isDirectory()&&!root.mkdirs()&&!root.isDirectory())throw new FileNotFoundException();
        File file=new File(root,name);
        try{
            if(!file.getCanonicalFile().getParentFile().equals(root.getCanonicalFile())||(!write&&!file.isFile()))throw new FileNotFoundException();
        }catch(IOException e){throw new FileNotFoundException();}
        return file;
    }
    public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException {
        boolean write=mode!=null&&(mode.contains("w")||mode.contains("a")||mode.contains("+"));
        File target=file(uri,write);
        int flags;
        try {
            flags=ParcelFileDescriptor.parseMode(mode);
        } catch (IllegalArgumentException error) {
            throw new FileNotFoundException("Unsupported file mode");
        }
        return ParcelFileDescriptor.open(target,flags);
    }
    public String getType(Uri uri){
        String name=uri.getLastPathSegment();
        if(name==null||!name.contains("."))return "application/octet-stream";
        String extension=name.substring(name.lastIndexOf('.')+1).toLowerCase(java.util.Locale.ROOT);
        if("apk".equals(extension))return "application/vnd.android.package-archive";
        String type=android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        return type==null?"application/octet-stream":type;
    }
    public Cursor query(Uri uri,String[] projection,String selection,String[] args,String order){try{File f=file(uri,false);String[] columns=projection==null?new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE}:projection;MatrixCursor cursor=new MatrixCursor(columns);Object[] values=new Object[columns.length];for(int i=0;i<columns.length;i++)values[i]=OpenableColumns.DISPLAY_NAME.equals(columns[i])?f.getName().replaceFirst("^[a-f0-9]{64}-",""):OpenableColumns.SIZE.equals(columns[i])?f.length():null;cursor.addRow(values);return cursor;}catch(FileNotFoundException e){return null;}}
    public Uri insert(Uri uri,ContentValues values){throw new UnsupportedOperationException();}
    public int update(Uri uri,ContentValues values,String s,String[] a){throw new UnsupportedOperationException();}
    public int delete(Uri uri,String s,String[] a){throw new UnsupportedOperationException();}
}
