package ro.ase.ie.dma08b.data;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;
import ro.ase.ie.dma08b.R;
import ro.ase.ie.dma08b.data.local.AppDatabase;
import ro.ase.ie.dma08b.data.local.TodoDao;
import ro.ase.ie.dma08b.model.Todo;
import ro.ase.ie.dma08b.network.ApiClient;
import ro.ase.ie.dma08b.network.TodoApi;

/**
 * The only class that knows where the data comes from: the network first, Room as a backup.
 * <ul>
 *   <li>Download OK → show the list and save a copy in the database.</li>
 *   <li>Download failed → show the copy saved last time, if there is one;
 *       otherwise report the error.</li>
 * </ul>
 * The caller never sees Retrofit, Room, HTTP codes or exceptions, only {@link LoadCallback}.
 */
public class TodoRepository {

    /** Result of a load. Exactly one of the two methods is called, on the main thread. */
    public interface LoadCallback {
        /**
         * @param todos     the list to show
         * @param fromCache true if the network failed and the list was read from the database
         *                  (it may be out of date)
         */
        void onSuccess(List<Todo> todos, boolean fromCache);

        /** @param messageRes string resource with a user-friendly text */
        void onError(int messageRes, Object... formatArgs);
    }

    private final TodoApi api = ApiClient.getTodoApi();
    private final TodoDao dao;

    // Room must not run on the main thread: one background thread for all database work
    private static final ExecutorService dbExecutor = Executors.newSingleThreadExecutor();
    // Posts database results back to the main thread
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public TodoRepository(Context context) {
        dao = AppDatabase.getInstance(context).todoDao();
    }

    /** @return the running call, so the caller can cancel it (e.g. in onDestroy) */
    public Call<List<Todo>> loadTodos(LoadCallback callback) {
        Call<List<Todo>> call = api.getTodos();

        // enqueue(): the request runs on OkHttp's threads, the callbacks come back on the main thread
        call.enqueue(new Callback<List<Todo>>() {
            @Override
            public void onResponse(@NonNull Call<List<Todo>> call,
                                   @NonNull Response<List<Todo>> response) {
                // onResponse is also called for 404 / 500: always check isSuccessful()
                if (response.isSuccessful() && response.body() != null) {
                    List<Todo> todos = response.body();
                    callback.onSuccess(todos, false);
                    saveToDatabase(todos);   // in the background, the screen doesn't wait for it
                } else {
                    loadFromDatabase(call, callback, R.string.error_server, response.code());
                }
            }

            @Override
            public void onFailure(@NonNull Call<List<Todo>> call, @NonNull Throwable t) {
                if (call.isCanceled()) {
                    return;   // we cancelled it ourselves: nobody is waiting for the result
                }
                if (t instanceof SocketTimeoutException) {
                    loadFromDatabase(call, callback, R.string.error_timeout);
                } else if (t instanceof IOException) {
                    // no connection, DNS failure, connection lost
                    loadFromDatabase(call, callback, R.string.error_no_connection);
                } else {
                    // anything else: usually the JSON does not match the model
                    loadFromDatabase(call, callback, R.string.error_unexpected);
                }
            }
        });
        return call;
    }

    // ---------- Room ----------

    private void saveToDatabase(List<Todo> todos) {
        dbExecutor.execute(() -> dao.replaceAll(todos));
    }

    /**
     * The network failed: read the saved copy on the background thread.
     * Empty database (e.g. first start without Internet) → report the network error instead.
     */
    private void loadFromDatabase(Call<List<Todo>> call, LoadCallback callback,
                                  int errorRes, Object... errorArgs) {
        dbExecutor.execute(() -> {
            List<Todo> cached = dao.getAll();   // background thread
            mainHandler.post(() -> {
                if (call.isCanceled()) {
                    return;   // cancelled while we were reading: nobody is waiting any more
                }
                if (cached.isEmpty()) {
                    callback.onError(errorRes, errorArgs);
                } else {
                    callback.onSuccess(cached, true);
                }
            });
        });
    }
}
