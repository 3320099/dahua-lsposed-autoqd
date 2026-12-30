package com.example.dahuacheckin;

/**
 * 只负责一件事：从积分商城页面读取 accesstoken / identifycode 并回传给 Java 缓存。
 * 签到本身完全由后台定时任务执行，页面内不再发任何签到请求。
 */
public final class CheckinJs {

    private CheckinJs() {
    }

    public static final String SCRIPT = """
            (function () {
              var blob = '';
              try {
                for (var i = 0; i < localStorage.length; i++) {
                  var k = localStorage.key(i);
                  blob += ' ' + k + ' ' + localStorage.getItem(k);
                }
                for (var j = 0; j < sessionStorage.length; j++) {
                  var k2 = sessionStorage.key(j);
                  blob += ' ' + k2 + ' ' + sessionStorage.getItem(k2);
                }
                blob += ' ' + document.cookie;
              } catch (e) {}
              var m = blob.match(/eyJ[A-Za-z0-9_-]+[.]eyJ[A-Za-z0-9_-]+[.][A-Za-z0-9_-]+/);
              var token = m ? m[0] : '';
              var identify = '';
              if (token) {
                try {
                  var p = token.split('.')[1].replace(/-/g, '+').replace(/_/g, '/');
                  while (p.length % 4) p += '=';
                  var payload = JSON.parse(decodeURIComponent(escape(atob(p))));
                  identify = payload.identifyCode || '';
                } catch (e) {}
              }
              if (!identify) {
                var q = blob.match(/['"]?(?:identifycode|identifyCode|uuid)['"]?[ ]*[:=][ ]*['"]([A-Za-z0-9_-]+)['"]/i);
                if (q) identify = q[1];
              }
              return JSON.stringify({ token: token, identify: identify });
            })()
            """;
}
