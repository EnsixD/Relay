package ru.relay.app;

import java.net.InetAddress;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Base64;

/** v1 is the compact form of an IPv4 Relay HTTPS profile with a 32-byte password and a leaf pin. */
final class ProxyLink {
    private static final String PREFIX="relay://v1/";
    private static final Base64.Encoder ENCODE=Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODE=Base64.getUrlDecoder();

    // Display label only. Authentication and TLS verification always use the imported profile.
    static String label(String scheme,String host,int port)throws Exception{
        String endpoint=scheme+"://"+host.toLowerCase(java.util.Locale.ROOT)+":"+port;
        byte[] digest=MessageDigest.getInstance("SHA-256").digest(endpoint.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String d=ENCODE.encodeToString(digest);
        return (d.equals("JBEhA-ZvP8PFxwTymu8XfiGwd3TwTfprb0v2Ehk-VUQ")
                ||d.equals("5LYLZDgxxuTMRZlWlu7fcb8LEFjc7Q18qT2SNyWSPQw"))?"RelayProxy":"";
    }

    private static String escape(String text)throws Exception{
        return URLEncoder.encode(text,"UTF-8").replace("+","%20");
    }
    static String export(String scheme,String host,int port,String user,String password,
                         String cert,String pin,boolean compact)throws Exception{
        if(!cert.isEmpty()&&pin.isEmpty()){
            pin=ENCODE.encodeToString(MessageDigest.getInstance("SHA-256").digest(DECODE.decode(cert)));
        }
        if(compact&&scheme.equals("https")&&user.equals("relay")&&host.matches("[0-9]+(\\.[0-9]+){3}")
                &&password.matches("[A-Za-z0-9_-]{43}")&&pin.matches("[A-Za-z0-9_-]{43}")){
            byte[] key=DECODE.decode(password);
            InetAddress address=InetAddress.getByName(host);
            if(ENCODE.encodeToString(key).equals(password)&&address.getHostAddress().equals(host)){
                ByteBuffer packed=ByteBuffer.allocate(70);
                packed.put(address.getAddress()).putShort((short)port).put(key).put(DECODE.decode(pin));
                return PREFIX+ENCODE.encodeToString(packed.array());
            }
        }
        String auth=user.isEmpty()?"":escape(user)+":"+escape(password)+"@";
        String server=host.contains(":")?"["+host+"]":host;
        return scheme+"://"+auth+server+":"+port+(pin.isEmpty()?"":"#pin="+pin);
    }
    static String expand(String text)throws Exception{
        if(!text.startsWith(PREFIX))return text;
        String raw=text.substring(PREFIX.length());
        if(raw.length()!=94)throw new IllegalArgumentException();
        byte[] bytes=DECODE.decode(raw);
        if(bytes.length!=70||!ENCODE.encodeToString(bytes).equals(raw))throw new IllegalArgumentException();
        ByteBuffer data=ByteBuffer.wrap(bytes);
        byte[] ip=new byte[4],key=new byte[32],pin=new byte[32];
        data.get(ip);
        int port=data.getShort()&65535;
        if(port==0)throw new IllegalArgumentException();
        data.get(key).get(pin);
        return export("https",InetAddress.getByAddress(ip).getHostAddress(),port,"relay",
                ENCODE.encodeToString(key),"",ENCODE.encodeToString(pin),false);
    }
}