package io.github.papilion.musedive.core;
import java.util.Map;
/** Returns a link.result body: {"ok":true,"payload":{...}} or {"ok":false,"error":"..."} (+optional payload). */
public interface CommandHandler { Map<String,Object> handle(String command, Map<String,Object> params); }
