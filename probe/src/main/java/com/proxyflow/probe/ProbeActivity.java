package com.proxyflow.probe;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import java.net.HttpURLConnection;
import java.net.URL;

/** Makes one HTTP request and logs "PROBE <code>" (tag ProxyFlowProbe). */
public class ProbeActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        System.setProperty("http.keepAlive", "false");
        if ("udp".equals(getIntent().getStringExtra("mode"))) {
            new Thread(() -> {
                String result;
                try (java.net.DatagramSocket ds = new java.net.DatagramSocket()) {
                    ds.setSoTimeout(10000);
                    java.net.InetAddress ntp = java.net.InetAddress.getByName("time.google.com");
                    byte[] req = new byte[48];
                    req[0] = 0x1B; // NTP v3, client
                    long start = System.nanoTime();
                    ds.send(new java.net.DatagramPacket(req, req.length, ntp, 123));
                    java.net.DatagramPacket resp = new java.net.DatagramPacket(new byte[512], 512);
                    ds.receive(resp);
                    long ms = (System.nanoTime() - start) / 1_000_000;
                    result = "UDP_PROBE ok " + ms + "ms " + resp.getLength() + " bytes from " + ntp.getHostAddress();
                } catch (Exception e) {
                    result = "UDP_PROBE_ERROR " + e;
                }
                Log.i("ProxyFlowProbe", result);
                runOnUiThread(this::finish);
            }).start();
            return;
        }
        String extra = getIntent().getStringExtra("url");
        final String url = extra != null ? extra : "http://www.gstatic.com/generate_204";
        new Thread(() -> {
            String result;
            String host = Uri.parse(url).getHost();
            String dns;
            try {
                dns = "dns=" + java.net.InetAddress.getByName(host).getHostAddress();
            } catch (Exception e) {
                dns = "dns_error=" + e.getMessage();
            }
            Log.i("ProxyFlowProbe", "DNS " + dns);
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(15000);
                c.setUseCaches(false);
                c.setRequestProperty("Connection", "close"); // fresh TCP connection every time
                result = "PROBE " + c.getResponseCode();
                c.disconnect();
            } catch (Exception e) {
                result = "PROBE_ERROR " + e;
            }
            Log.i("ProxyFlowProbe", result);
            runOnUiThread(this::finish);
        }).start();
    }
}
