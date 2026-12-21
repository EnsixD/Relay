package ru.relay.app;

import android.app.*;
import android.content.*;
import android.graphics.Color;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import android.webkit.*;
import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

/** Remote sites never receive the native interface used by the local settings page. */
public class Browser extends Activity {
    private WebView page;
    private TextView title;
    private boolean ru;
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    @Override public void onCreate(Bundle saved){
        super.onCreate(saved);ru=getIntent().getBooleanExtra("ru",false);
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);
        LinearLayout bar=new LinearLayout(this);bar.setGravity(Gravity.CENTER_VERTICAL);
        title=new TextView(this);title.setSingleLine(true);title.setTextColor(Color.rgb(190,251,154));title.setTextSize(15);
        title.setPadding(dp(16),0,dp(8),0);
        bar.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        Button close=new Button(this, null,android.R.attr.borderlessButtonStyle);
        close.setText(ru?"Закрыть":"Close");close.setOnClickListener(v->finish());bar.addView(close);
        root.addView(bar,-1,dp(52));
        ProgressBar progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        root.addView(progress,-1,dp(3));
        page=new WebView(this);root.addView(page,new LinearLayout.LayoutParams(-1,0,1));setContentView(root);
        page.getSettings().setJavaScriptEnabled(true);page.getSettings().setDomStorageEnabled(true);
        page.getSettings().setAllowFileAccess(false);page.getSettings().setAllowContentAccess(false);
        page.getSettings().setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        page.setWebChromeClient(new WebChromeClient(){
            @Override public void onProgressChanged(WebView view,int n){progress.setProgress(n);progress.setVisibility(n<100?View.VISIBLE:View.INVISIBLE);}
        });
        page.setWebViewClient(new WebViewClient(){
            @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest request){
                return !"https".equals(request.getUrl().getScheme());
            }
            @Override public void onPageStarted(WebView view,String url,android.graphics.Bitmap icon){
                title.setText("Relay   ·   "+android.net.Uri.parse(url).getHost());
            }
        });
        try{
            if(!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE))throw new UnsupportedOperationException();
            int port=getIntent().getIntExtra("port",0);
            if(port<=0)throw new IllegalArgumentException();
            ProxyConfig proxy=new ProxyConfig.Builder().addProxyRule("http://127.0.0.1:"+port).removeImplicitRules().build();
            ProxyController.getInstance().setProxyOverride(proxy,getMainExecutor(),()->{
                if(!isFinishing()&&!isDestroyed())page.loadUrl(getIntent().getStringExtra("url"));
            });
        }catch(RuntimeException|LinkageError e){
            Toast.makeText(this,ru?"Обновите Android System WebView. Сайт не открыт.":"Update Android System WebView. The site was not opened.",Toast.LENGTH_LONG).show();
            finish();
        }
    }
    @Override public void onBackPressed(){if(page.canGoBack())page.goBack();else finish();}
    @Override protected void onDestroy(){page.stopLoading();page.destroy();super.onDestroy();}
}
