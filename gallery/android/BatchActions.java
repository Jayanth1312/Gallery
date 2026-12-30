package dev.bloodnative.tour;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.provider.MediaStore.MediaColumns;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

final class BatchActions {
    private static final int TRASH=8253, MOVE=8254, PDF=8255, RESTORE=8256, PERMANENT=8257;
    private final Activity host;
    private final MediaStoreBridge grid;
    private final ContentResolver resolver;
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private ArrayList<Uri> uris;
    private long[] ids;
    private String destination;
    private boolean busy, movies;
    private int pending;
    private FolderSheet picker;

    BatchActions(Activity host,MediaStoreBridge grid) {
        this.host=host;
        this.grid=grid;
        resolver=host.getContentResolver();
    }

    void close() {
        if (picker!=null) picker.dismiss();
        io.shutdownNow();
    }
    private void message(String text) { Toast.makeText(host,text,Toast.LENGTH_SHORT).show(); }

    private <T> void work(Callable<T> job,Consumer<T> done) {
        busy=true;
        io.execute(() -> {
            try {
                T result=job.call();
                grid.post(() -> {
                    busy=false;
                    if (!io.isShutdown()) done.accept(result);
                });
            } catch (Exception ex) {
                grid.post(() -> {
                    busy=false;
                    if (!io.isShutdown()) message("Could not complete this action");
                });
            }
        });
    }

    static final class Selection {
        final ArrayList<Uri> uris;
        final long[] ids;
        boolean photos, movies;

        Selection(MediaIndex index,BitSet selected,boolean idsOnly) {
            ids=new long[selected.cardinality()];
            uris=new ArrayList<>(idsOnly ? 0 : ids.length);
            int position=0;
            for (int i=selected.nextSetBit(0);i>=0;i=selected.nextSetBit(i+1)) {
                if ((position&255)==0 && Thread.currentThread().isInterrupted())
                    throw new CancellationException();
                long id=index.id(i);
                ids[position++]=id;
                if (idsOnly) continue;
                photos |= id>0;
                movies |= id<0;
                uris.add(index.uri(i));
            }
        }
    }

    void run(String action,MediaIndex index,BitSet selected,boolean allLiked) {
        if (busy || pending!=0 || index==null) return;
        BitSet snapshot=(BitSet)selected.clone();
        boolean idsOnly="star".equals(action) || "adjust".equals(action);
        if ("share".equals(action)) {
            work(() -> {
                Selection batch=new Selection(index,snapshot,false);
                return ViewerFiles.shareIntent(batch.uris,batch.photos,batch.movies);
            }, out -> {
                if (grid.media()==index && selected.equals(snapshot) && !host.isFinishing()) share(out);
            });
            return;
        }
        work(() -> new Selection(index,snapshot,idsOnly), batch -> {
            if (grid.media()!=index || !selected.equals(snapshot) || host.isFinishing()) return;
            ids=batch.ids;
            uris=batch.uris;
            movies=batch.movies;
            dispatch(action,index,allLiked);
        });
    }

    private void dispatch(String action,MediaIndex index,boolean allLiked) {
        switch(action) {
            case "star":
                SharedPreferences prefs=host.getSharedPreferences("gallery-stars",0);
                work(() -> {
                    SharedPreferences.Editor edit=prefs.edit();
                    for (long id:ids) edit.putBoolean(Long.toString(id),!allLiked);
                    return edit;
                }, edit -> {
                    edit.putLong("revision",prefs.getLong("revision",0)+1).apply();
                    grid.finishSelection();
                    grid.onStarChanged();
                });
                break;
            case "delete":
                if (Build.VERSION.SDK_INT<30) {
                    message("Moving items to the bin requires Android 11 or later");
                    return;
                }
                request(index.scan.trash ? PERMANENT : TRASH);
                break;
            case "restore":
                if (index.scan.trash) request(RESTORE);
                break;
            case "move": albums(false); break;
            case "copy": albums(true); break;
            case "adjust": adjust(); break;
            case "pdf":
                if (movies) return;
                try {
                    host.startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf")
                        .putExtra(Intent.EXTRA_TITLE,"Gallery.pdf"),PDF);
                    pending=PDF;
                } catch (RuntimeException error) { message("No document picker available"); }
                break;
        }
    }

    private void share(Intent out) {
        try { host.startActivity(Intent.createChooser(out,"Share")); }
        catch (RuntimeException error) { message("Unable to share this selection"); }
    }

    private void adjust() {
        Calendar date=Calendar.getInstance();
        new DatePickerDialog(host,(picker,y,m,d) -> {
            date.set(y,m,d);
            new TimePickerDialog(host,(view,h,min) -> {
                date.set(y,m,d,h,min,0);
                date.set(Calendar.MILLISECOND,0);
                if (y<1970 || y>2037) { message("Choose a year from 1970 to 2037"); return; }
                new AlertDialog.Builder(host).setTitle("Adjust date & time")
                    .setMessage("Use this date and time for "+ids.length+" selected items in Gallery only?")
                    .setNegativeButton("Cancel",null).setPositiveButton("Apply",(dialog,which) -> {
                        long time=date.getTimeInMillis();
                        work(() -> {
                            SharedPreferences.Editor edit=host.getSharedPreferences("capture_dates",0).edit();
                            for (long id:ids) edit.putLong(Long.toString(id),time);
                            CaptureDates.apply(edit);
                            return true;
                        }, saved -> {
                            grid.finishSelection();
                            grid.dateChanged();
                        });
                    }).show();
            },date.get(Calendar.HOUR_OF_DAY),date.get(Calendar.MINUTE),true).show();
        },date.get(Calendar.YEAR),date.get(Calendar.MONTH),date.get(Calendar.DAY_OF_MONTH)).show();
    }

    private void albums(boolean copy) {
        work(() -> {
            ViewerFiles.Details source=ViewerFiles.details(resolver,uris.get(0),false,false);
            return ViewerFiles.albums(resolver,source);
        }, folders -> {
            picker=new FolderSheet(host,copy,uris.get(0),ids.length,folders,path -> {
                if (path==null) newAlbum(copy);
                else transfer(path,copy);
            });
            picker.show();
        });
    }

    private void newAlbum(boolean copy) {
        EditText name=new EditText(host);
        name.setSingleLine();
        name.setHint("Folder name");
        new AlertDialog.Builder(host).setTitle("New folder").setView(name)
            .setNegativeButton("Cancel",null).setPositiveButton("Create",(dialog,w) -> {
                try { transfer("DCIM/"+ViewerFiles.checkedName(name.getText().toString())+"/",copy); }
                catch (IllegalArgumentException error) { message("Choose a valid folder name"); }
            }).show();
    }

    private void transfer(String path,boolean copy) {
        destination=path;
        if (copy) write(true);
        else if (Build.VERSION.SDK_INT>=30) request(MOVE);
        else message("Moving multiple items requires Android 11 or later");
    }

    private void write(boolean copy) {
        work(() -> {
            int completed=0;
            ContentValues values=new ContentValues();
            values.put(MediaColumns.RELATIVE_PATH,destination);
            for (int i=0;i<ids.length;i++) {
                if (Thread.currentThread().isInterrupted()) break;
                try {
                    Uri uri=uris.get(i);
                    if (copy) ViewerFiles.copy(resolver,uri,ViewerFiles.details(resolver,uri,false,false),destination,ids[i]<0);
                    else if (resolver.update(uri,values,null,null)!=1) continue;
                    completed++;
                } catch (Exception unavailable) { /* Report partial completion below. */ }
            }
            return completed;
        }, count -> {
            message((copy ? "Copied " : "Moved ")+count+" of "+ids.length);
            if (count>0) { grid.finishSelection(); grid.refresh(); }
        });
    }

    private void request(int code) {
        try {
            PendingIntent prompt=code==MOVE ? MediaStore.createWriteRequest(resolver,uris)
                : ViewerFiles.binRequest(resolver,uris,code==RESTORE,code==PERMANENT);
            host.startIntentSenderForResult(prompt.getIntentSender(),code,null,0,0,0);
            pending=code;
        } catch (Exception ex) { message("Unable to request access for this selection"); }
    }

    boolean result(int code,int result,Intent data) {
        if (pending==0 || code!=pending) return false;
        pending=0;
        if (result!=Activity.RESULT_OK) return true;
        if (code==TRASH || code==RESTORE || code==PERMANENT) { grid.finishSelection(); grid.refresh(); }
        else if (code==MOVE) write(false);
        else if (code==PDF && data!=null && data.getData()!=null)
            work(() -> { ViewerFiles.pdf(resolver,uris,data.getData()); return true; },
                ok -> { message("PDF saved"); grid.finishSelection(); });
        return true;
    }
}
