package dev.codexlan.remote;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import java.io.*;
import java.util.Collection;
import java.util.function.BooleanSupplier;
import java.util.zip.*;
import org.json.*;

final class FolderTransfer {
    private static String segment(String name)throws IOException{
        if(name.isEmpty()||name.equals(".")||name.equals("..")||name.contains("/")||name.contains("\\")||name.contains(":"))
            throw new IOException("文件名不支持打包");
        return name;
    }
    private static void copy(InputStream source,OutputStream target,BooleanSupplier canceled)throws IOException{
        if(source==null)throw new IOException("文件不可读");
        byte[] buffer=new byte[65536];int count;
        while((count=source.read(buffer))!=-1){
            if(canceled.getAsBoolean()||Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            target.write(buffer,0,count);
        }
    }
    static void pack(ContentResolver resolver,Uri tree,File target,BooleanSupplier canceled)throws IOException{
        try(ZipOutputStream zip=new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(target)))){
            zip.setLevel(Deflater.NO_COMPRESSION);
            packChildren(resolver,tree,DocumentsContract.getTreeDocumentId(tree),"",zip,canceled,0);
        }
    }
    private static void packChildren(ContentResolver resolver,Uri tree,String id,String prefix,ZipOutputStream zip,BooleanSupplier canceled,int depth)throws IOException{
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
                    copy(input,zip,canceled);
                }
                zip.closeEntry();
                if(directory)packChildren(resolver,tree,child,name+"/",zip,canceled,depth+1);
            }
        }
    }
    static void fetch(RemoteApi api,String chat,Collection<JSONObject> rows,File target,BooleanSupplier canceled)throws Exception{
        try(ZipOutputStream zip=new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(target)))){
            zip.setLevel(Deflater.NO_COMPRESSION);
            for(JSONObject row:rows)fetchEntry(api,chat,row,"",target.getParentFile(),zip,canceled,0);
        }
    }
    private static void fetchEntry(RemoteApi api,String chat,JSONObject row,String prefix,File cache,ZipOutputStream zip,BooleanSupplier canceled,int depth)throws Exception{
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
                for(int i=0;i<files.length();i++)fetchEntry(api,chat,files.getJSONObject(i),name+"/",cache,zip,canceled,depth+1);
                offset=page.optInt("next",-1);
            }while(offset>0);
            return;
        }
        File part=File.createTempFile("folder-",".tmp",cache);
        try{
            api.downloadTo(part,chat,id,false,(n,total)->{},"&computer=1");
            zip.putNextEntry(new ZipEntry(name));
            try(InputStream input=new FileInputStream(part)){copy(input,zip,canceled);}
            zip.closeEntry();
        }finally{part.delete();new File(part+".etag").delete();}
    }
}
