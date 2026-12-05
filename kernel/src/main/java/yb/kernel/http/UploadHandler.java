package yb.kernel.http;

import io.javalin.http.Context;

import java.io.InputStream;

/**
 * Handler einer Upload-Route, siehe {@code ModuleContext.upload}. {@code body} bricht nach dem Limit der Route
 * mit {@code ApiError(413, "http.too_large")} ab, auch bei {@code Transfer-Encoding: chunked}.
 */
@FunctionalInterface
public interface UploadHandler {

    void handle(Context ctx, InputStream body) throws Exception;
}
