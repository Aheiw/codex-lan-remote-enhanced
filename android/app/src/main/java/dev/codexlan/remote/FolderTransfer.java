package dev.codexlan.remote;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import java.io.*;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.zip.*;
import org.json.*;

final class FolderTransfer {
    private static final Pattern FILE_ID = Pattern.compile("[a-f0-9]{64}");
    private final ZipOutputStream zip;
    private final BooleanSupplier canceled;
    // Entries are written sequentially. Keep the buffer local to this archive, even during recursion.
    private byte[] buffer;

    private FolderTransfer(ZipOutputStream zip, BooleanSupplier canceled) {
        this.zip = zip;
        this.canceled = canceled;
        zip.setLevel(Deflater.NO_COMPRESSION);
    }

    private static String segment(String name)throws IOException{
        if(name.isEmpty()||name.equals(".")||name.equals("..")||name.contains("/")||name.contains("\\")||name.contains(":"))
            throw new IOException("文件名不支持打包");
        return name;
    }
    private void copy(InputStream source) throws IOException {
        if (source == null) throw new IOException("文件不可读");
        if (buffer == null) buffer = new byte[65536];
        int count;
        while ((count = source.read(buffer)) != -1) {
            if (canceled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            zip.write(buffer, 0, count);
        }
    }
    static void pack(ContentResolver resolver,Uri tree,File target,BooleanSupplier canceled)throws IOException{
        try(ZipOutputStream zip=new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(target)))){
            new FolderTransfer(zip, canceled).packChildren(resolver, tree, DocumentsContract.getTreeDocumentId(tree), "", 0);
        }
    }
    private void packChildren(ContentResolver resolver, Uri tree, String id, String prefix, int depth) throws IOException {
        if(depth>64)throw new IOException("文件夹层级过多");
        Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree,id);
        try(Cursor cursor=resolver.query(children,new String[]{Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE},null,null,null)){
            if(cursor==null)throw new IOException("目录无法读取");
            while(cursor.moveToNext()){
                if(canceled.getAsBoolean())throw new InterruptedIOException();
                String child=cursor.getString(0),name=prefix+segment(cursor.getString(1));
                boolean directory=Document.MIME_TYPE_DIR.equals(cursor.getString(2));
                zip.putNextEntry(new ZipEntry(name+(directory?"/":"")));
                if(!directory)try(InputStream input=resolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree,child))){
                    copy(input);
                }
                zip.closeEntry();
                if (directory) packChildren(resolver, tree, child, name + "/", depth + 1);
            }
        }
    }
    static void clear(File target){
        File cache=new File(target+".entries");
        File[] files=cache.listFiles();
        if(files!=null)for(File file:files)file.delete();
        cache.delete();
    }
    static void fetch(RemoteApi api,String chat,JSONArray rows,File target,BooleanSupplier canceled,RemoteApi.DownloadProgress progress)throws Exception{
        File cache=new File(target+".entries");
        if(!cache.isDirectory()&&!cache.mkdirs())throw new FileNotFoundException("无法建立文件夹缓存");
        try(ZipOutputStream zip=new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(target)))){
            FolderTransfer archive = new FolderTransfer(zip, canceled);
            for (int i = 0; i < rows.length(); i++) {
                archive.fetchEntry(api, chat, rows.getJSONObject(i), "", cache, progress, 0);
            }
        }
    }
    private void fetchEntry(RemoteApi api, String chat, JSONObject row, String prefix, File cache,
                            RemoteApi.DownloadProgress progress, int depth) throws Exception {
        if(depth>64)throw new IOException("文件夹层级过多");
        if(canceled.getAsBoolean())throw new InterruptedIOException();
        String id=row.getString("id"),name=prefix+segment(row.getString("name"));
        if(row.optBoolean("directory")){
            zip.putNextEntry(new ZipEntry(name+"/"));zip.closeEntry();
            int offset=0;
            do{
                JSONObject body=new JSONObject().put("threadId",chat).put("id",id).put("offset",offset);
                JSONObject page=api.call("POST","/v1/computer-files/list",body,null);
                JSONArray files=page.getJSONArray("entries");
                for (int i = 0; i < files.length(); i++) {
                    fetchEntry(api, chat, files.getJSONObject(i), name + "/", cache, progress, depth + 1);
                }
                offset=page.optInt("next",-1);
            }while(offset>0);
            return;
        }
        if (!FILE_ID.matcher(id).matches()) throw new IOException("电脑文件编号无效");
        File part=new File(cache,id+".part"),complete=new File(cache,id);
        if(!complete.isFile()){
            api.downloadTo(part,chat,id,false,progress,"&computer=1");
            if(!part.renameTo(complete))throw new FileNotFoundException("无法保存文件夹内容");
        }
        zip.putNextEntry(new ZipEntry(name));
        try (InputStream input = new FileInputStream(complete)) { copy(input); }
        zip.closeEntry();
    }
}
