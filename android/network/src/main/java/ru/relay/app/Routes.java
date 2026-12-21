package ru.relay.app;

import android.content.Context;
import org.json.*;
import java.util.*;
import java.util.regex.Pattern;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import javax.net.ssl.HttpsURLConnection;

final class Routes {
    interface Progress {void update(String label,int done,int total);}
    static String asset(Context c,String name)throws Exception{
        try(InputStream in=c.getAssets().open(name)){
            return new String(read(in,1000000,null,"",0),StandardCharsets.UTF_8);
        }
    }
    static byte[] read(InputStream in,int max,Progress progress,String label,int size)throws IOException{
        ByteArrayOutputStream buf=new ByteArrayOutputStream();
        byte[] chunk=new byte[32768];int n;long last=0;
        while((n=in.read(chunk))!=-1){
            if(buf.size()+n>max)throw new IOException("File too large");
            buf.write(chunk,0,n);
            if(progress!=null&&System.currentTimeMillis()-last>120){
                progress.update(label,buf.size(),size);
                last=System.currentTimeMillis();
            }
        }
        if(progress!=null)progress.update(label,buf.size(),size);
        return buf.toByteArray();
    }
    final List<Group> groups=new ArrayList<>();
    final String fallback,strategy;
    JSONObject summary;
    private static class Group {
        final String action;
        final HashSet<String> suffix=new HashSet<>(),exact=new HashSet<>();
        final ArrayList<String> keywords=new ArrayList<>();
        final ArrayList<Pattern> patterns=new ArrayList<>();
        final HashMap<Integer,Set<String>> nets=new HashMap<>();
        Group(String a){action=a;}
        static String prefix(byte[] b,int n){
            if(n<0||n>b.length*8)throw new IllegalArgumentException();
            byte[] copy=Arrays.copyOf(b,(n+7)/8);
            if(n%8!=0)copy[copy.length-1]&=(byte)(255<<(8-n%8));
            return b.length+new String(copy,StandardCharsets.ISO_8859_1);
        }
        void network(byte[] b,int n){
            nets.computeIfAbsent(n,x->new HashSet<>()).add(prefix(b,n));
        }
        boolean matches(String name,InetAddress[] ips){
            if(exact.contains(name))return true;
            String h=name;
            while(!h.isEmpty()){
                if(suffix.contains(h))return true;
                int dot=h.indexOf('.');
                if(dot<0)break;
                h=h.substring(dot+1);
            }
            for(String s:keywords)if(name.contains(s))return true;
            for(Pattern p:patterns)if(p.matcher(name).find())return true;
            if(ips!=null)for(InetAddress addr:ips){
                byte[] b=addr.getAddress();
                for(int n:nets.keySet())if(n<=b.length*8&&nets.get(n).contains(prefix(b,n)))return true;
            }
            return false;
        }
        void domain(int kind,String value){
            switch(kind){
                case 0:keywords.add(value);break;
                case 1:patterns.add(Pattern.compile(value));break;
                case 2:suffix.add(value.toLowerCase(Locale.ROOT));break;
                case 3:exact.add(value.toLowerCase(Locale.ROOT));break;
                default:throw new IllegalArgumentException();
            }
        }
    }
    Group add(String action){Group g=new Group(action);groups.add(g);return g;}
    void manual(String list,String action){
        Group g=add(action);
        for(String s:list.toLowerCase(Locale.ROOT).split("[,\\s]+")){
            if(s.isEmpty())continue;
            if(s.startsWith("*."))s=s.substring(2);
            String ascii=IDN.toASCII(s,IDN.USE_STD3_ASCII_RULES);
            if(ascii.length()>253)throw new IllegalArgumentException();
            g.suffix.add(ascii);
        }
    }
    void defaults(JSONArray names,String action)throws Exception{
        Group g=add(action);
        for(int i=0;i<names.length();i++)g.suffix.add(names.getString(i));
    }
    static JSONObject parse(Context c,String input)throws Exception{
        String raw=input.trim().replace("\\: ",":").replace("\\:",":");
        if(raw.equals("RoscomVPN"))raw=asset(c,"RoscomVPN.json");
        if(raw.startsWith("happ://routing/onadd/")){
            String encoded=raw.substring("happ://routing/onadd/".length()).replace("-","+").replace("_","/").replace("\\","").trim();
            raw=new String(Base64.getDecoder().decode(encoded),StandardCharsets.UTF_8);
        }
        return new JSONObject(raw);
    }
    Routes(Context c,JSONObject prefs,String raw,Progress progress)throws Exception{
        JSONObject def=new JSONObject(asset(c,"defaults.json"));
        manual(prefs.optString("force"),"proxy");
        manual(prefs.optString("direct"),"direct");
        boolean profile=!raw.isEmpty();
        if(profile){
            JSONObject p=parse(c,raw);
            if(prefs.optBoolean("priority",true))defaults(def.getJSONArray("SERVICES"),"proxy");
            String order=p.optString("RouteOrder","block-proxy-direct").toLowerCase(Locale.ROOT);
            if(!new HashSet<>(Arrays.asList(order.split("-"))).equals(new HashSet<>(Arrays.asList("block","proxy","direct")))||order.split("-").length!=3)throw new IllegalArgumentException();
            JSONObject counts=new JSONObject();int count=0;
            Map<String,List<Group>> sites=new HashMap<>(),ips=new HashMap<>();
            for(String tag:order.split("-")){
                String title=Character.toUpperCase(tag.charAt(0))+tag.substring(1);
                int total=0;
                for(String part:new String[]{"Sites","Ip"}){
                    JSONArray values=p.optJSONArray(title+part);
                    if(values==null)continue;
                    Group g=add(tag);total+=values.length();
                    for(int i=0;i<values.length();i++){
                        String val=values.getString(i);
                        if(val.isEmpty()||val.length()>2048)throw new IllegalArgumentException();
                        if(val.startsWith("geosite:")||val.startsWith("geoip:")){
                            Map<String,List<Group>> map=val.startsWith("geoip:")?ips:sites;
                            map.computeIfAbsent(val.substring(val.indexOf(':')+1).toLowerCase(Locale.ROOT),x->new ArrayList<>()).add(g);
                        }else if(part.equals("Ip")){
                            String[] pair=val.split("/");
                            if(!literal(pair[0]))throw new IllegalArgumentException();
                            byte[] ip=InetAddress.getByName(pair[0]).getAddress();
                            g.network(ip,pair.length==2?Integer.parseInt(pair[1]):ip.length*8);
                        }else{
                            int j=val.indexOf(':');
                            int type=j<0?0:Arrays.asList("keyword","regexp","domain","full").indexOf(val.substring(0,j));
                            g.domain(type,val.substring(j+1));
                        }
                    }
                }
                counts.put(tag,total);count+=total;
            }
            if(count==0)throw new IllegalArgumentException();
            if(!sites.isEmpty())geo(c,p.optString("Geositeurl",p.optString("GeoSiteUrl")),"geosite.dat",sites,false,progress);
            if(!ips.isEmpty())geo(c,p.optString("Geoipurl",p.optString("GeoIPUrl")),"geoip.dat",ips,true,progress);
            fallback=p.optBoolean("GlobalProxy",true)?"proxy":"direct";
            strategy=p.optString("DomainStrategy","AsIs");
            summary=new JSONObject().put("name",p.optString("Name","HAPP")).put("counts",counts).put("final",fallback);
        }else{
            boolean selected=prefs.optBoolean("selective",true);
            if(selected)defaults(def.getJSONArray("SERVICES"),"proxy");
            fallback=selected?"direct":"proxy";strategy="AsIs";
        }
        if(prefs.optBoolean("bypass",true))defaults(def.getJSONArray("DIRECT"),"direct");
    }
    static boolean literal(String h){return h.contains(":")||h.matches("[0-9.]+");}
    String choose(String hostname){
        String host=hostname.toLowerCase(Locale.ROOT);
        if(host.endsWith("."))host=host.substring(0,host.length()-1);
        if(host.equals("api.ipify.org")||host.equals("checkip.amazonaws.com"))return "proxy";
        boolean ip=literal(host);
        InetAddress[] addresses=null;
        if(ip||strategy.equals("IPOnDemand"))try{addresses=InetAddress.getAllByName(host);}catch(IOException ignored){}
        for(Group g:groups)if(g.matches(host,addresses))return g.action;
        if(addresses==null&&strategy.equals("IPIfNonMatch"))try{
            addresses=InetAddress.getAllByName(host);
            for(Group g:groups)if(!g.nets.isEmpty()&&g.matches(host,addresses))return g.action;
        }catch(IOException ignored){}
        return ip&&summary==null?"proxy":fallback;
    }
    static void geo(Context c,String url,String name,Map<String,List<Group>> need,boolean ip,Progress progress)throws Exception{
        byte[] hash=MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
        File file=new File(c.getFilesDir(),Base64.getUrlEncoder().encodeToString(hash)+name);
        byte[] data;
        if(file.isFile()){
            try(InputStream in=new FileInputStream(file)){data=read(in,28000000,null,name,0);}
        }else{
            URL u=new URL(url);
            if(!"https".equals(u.getProtocol())||u.getUserInfo()!=null||(u.getPort()!=-1&&u.getPort()!=443))throw new IOException();
            for(InetAddress a:InetAddress.getAllByName(u.getHost()))
                if(a.isAnyLocalAddress()||a.isLoopbackAddress()||a.isSiteLocalAddress()||a.isLinkLocalAddress()||a.isMulticastAddress()||(a.getAddress()[0]&254)==252&&a.getAddress().length==16)throw new IOException();
            HttpsURLConnection con=(HttpsURLConnection)u.openConnection(Proxy.NO_PROXY);
            con.setInstanceFollowRedirects(false);con.setConnectTimeout(12000);con.setReadTimeout(18000);
            con.setRequestProperty("Accept-Encoding","identity");
            try{
                if(con.getResponseCode()!=200)throw new IOException();
                try(InputStream in=con.getInputStream()){data=read(in,28000000,progress,name,con.getContentLength());}
            }finally{con.disconnect();}
        }
        GeoReader r=new GeoReader(data,0,data.length);
        while(r.more()){
            GeoReader group=r.msg();
            if(group.num()!=10)throw new IOException();
            String code=group.text().toLowerCase(Locale.ROOT);
            List<Group> targets=need.remove(code);
            if(targets==null)continue;
            while(group.more()){
                int type=group.num();
                if(type!=18){group.skip(type);continue;}
                GeoReader entry=group.slice();
                int kind=0;
                byte[] raw=null;
                while(entry.more()){
                    int t=entry.num();
                    if(t==(ip?16:8))kind=entry.num();
                    else if(t==(ip?10:18))raw=entry.bytes();
                    else entry.skip(t);
                }
                if(raw==null)throw new IOException();
                for(Group g:targets)if(ip)g.network(raw,kind);else g.domain(kind,new String(raw,StandardCharsets.UTF_8));
            }
        }
        if(!need.isEmpty())throw new IOException("Missing Geo groups");
        if(!file.exists()){
            File tmp=File.createTempFile("geo","tmp",c.getFilesDir());
            try(FileOutputStream out=new FileOutputStream(tmp)){out.write(data);}
            if(!tmp.renameTo(file))tmp.delete();
        }
    }
    static class GeoReader{
        final byte[] a;int pos;final int end;
        GeoReader(byte[] a,int pos,int end){this.a=a;this.pos=pos;this.end=end;}
        boolean more(){return pos<end;}
        int num()throws IOException{
            int x=0;
            for(int i=0;i<5&&more();i++){int b=a[pos++]&255;x|=(b&127)<<(7*i);if(b<128)return x;}
            throw new IOException();
        }
        GeoReader slice()throws IOException{
            int n=num();
            if(n<0||n>end-pos)throw new IOException();
            pos+=n;return new GeoReader(a,pos-n,pos);
        }
        GeoReader msg()throws IOException{if(num()!=10)throw new IOException();return slice();}
        byte[] bytes()throws IOException{GeoReader s=slice();return Arrays.copyOfRange(a,s.pos,s.end);}
        String text()throws IOException{return new String(bytes(),StandardCharsets.UTF_8);}
        void skip(int t)throws IOException{if((t&7)==2)slice();else if((t&7)==0)num();else throw new IOException();}
    }
}
