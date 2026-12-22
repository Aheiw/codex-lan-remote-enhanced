package dev.codexlan.remote;

/** Show useful failure stages without exposing server responses, URLs or credentials. */
final class ConnectionFailure {
    static String pairing(Exception error) {
        if (error instanceof RemoteApi.ApiException http) {
            if (http.status == 409) return "电脑授权设备已满，请在电脑的手机连接设置中撤销不用的设备后重试";
            if (http.status == 429) return "配对次数过多，请等一分钟后重试";
        }
        return describe(error);
    }

    static String describe(Exception error){
        for(Throwable cause=error;cause!=null;cause=cause.getCause()){
            if(cause instanceof javax.net.ssl.SSLException && ReconnectPolicy.transportFailed(error))
                return "电脑连接中断";
            if(cause instanceof javax.net.ssl.SSLException||cause instanceof java.security.cert.CertificateException)
                return "电脑证书验证失败，请核对已配对电脑及证书有效期";
            if(cause instanceof RemoteApi.ApiException){
                int status=((RemoteApi.ApiException)cause).status;
                switch(status){
                    case 401:return "手机授权已失效，请重新配对电脑";
                    case 403:return "电脑未允许访问，请检查插件的聊天授权与组网免扫码设置";
                    case 404:return "电脑接口或聊天不存在，请检查插件版本与聊天列表";
                    case 429:return "电脑正在处理其他同步请求";
                    default:return "电脑服务返回错误（HTTP "+status+"）";
                }
            }
            if(cause instanceof java.net.SocketTimeoutException)return "电脑响应超时，请检查组网链路、插件端口和防火墙";
            if(cause instanceof java.net.ConnectException)return "电脑聊天端口无法连接，请检查插件是否启动以及端口设置";
            if(cause instanceof java.net.NoRouteToHostException)return "暂时无法到达电脑，请检查组网状态和电脑虚拟 IP";
            if(cause instanceof java.net.UnknownHostException)return "电脑地址无法解析，请检查连接地址";
            if(cause instanceof org.json.JSONException)return "电脑返回的数据格式不兼容，请检查插件版本";
        }
        return "聊天同步未完成（"+error.getClass().getSimpleName()+"）";
    }
}
