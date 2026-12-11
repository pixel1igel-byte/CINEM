package com.cinem.production;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public class LocalDatabase extends SQLiteOpenHelper {
    public LocalDatabase(Context c){super(c,"cinem_local.db",null,1);}
    @Override public void onCreate(SQLiteDatabase db){
        db.execSQL("CREATE TABLE records (id TEXT PRIMARY KEY,module TEXT NOT NULL,payload TEXT NOT NULL,updated_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX idx_records_module ON records(module)");
    }
    @Override public void onUpgrade(SQLiteDatabase db,int oldVersion,int newVersion){}
    public synchronized JSONArray all(){
        JSONArray out=new JSONArray();
        try(Cursor c=getReadableDatabase().rawQuery("SELECT id,module,payload,updated_at FROM records ORDER BY updated_at DESC",null)){
            while(c.moveToNext()){JSONObject row=new JSONObject();row.put("id",c.getString(0));row.put("module",c.getString(1));row.put("data",new JSONObject(c.getString(2)));row.put("updatedAt",c.getLong(3));out.put(row);}
        }catch(Exception ignored){}
        return out;
    }
    public synchronized boolean put(String raw){
        try{JSONObject o=new JSONObject(raw);ContentValues v=new ContentValues();v.put("id",o.getString("id"));v.put("module",o.getString("module"));v.put("payload",o.getJSONObject("data").toString());v.put("updated_at",System.currentTimeMillis());return getWritableDatabase().insertWithOnConflict("records",null,v,SQLiteDatabase.CONFLICT_REPLACE)!=-1;}
        catch(Exception e){return false;}
    }
    public synchronized boolean remove(String id){return getWritableDatabase().delete("records","id=?",new String[]{id})>0;}
    public synchronized boolean replaceAll(String raw){
        SQLiteDatabase db=getWritableDatabase();try{JSONArray a=new JSONArray(raw);db.beginTransaction();db.delete("records",null,null);
            for(int i=0;i<a.length();i++){JSONObject o=a.getJSONObject(i);ContentValues v=new ContentValues();v.put("id",o.getString("id"));v.put("module",o.getString("module"));v.put("payload",o.getJSONObject("data").toString());v.put("updated_at",System.currentTimeMillis());if(db.insertWithOnConflict("records",null,v,SQLiteDatabase.CONFLICT_REPLACE)==-1)throw new JSONException("Invalid record");}
            db.setTransactionSuccessful();return true;
        }catch(Exception e){return false;}finally{if(db.inTransaction())db.endTransaction();}
    }
}