package dev.aegisflow.api;
import org.springframework.core.MethodParameter;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;
import org.springframework.web.server.ResponseStatusException;
import java.io.*;
import java.lang.reflect.Type;

@ControllerAdvice
public class JsonBodyLimit extends RequestBodyAdviceAdapter {
    static final int MAX_BYTES=512*1024;
    @Override public boolean supports(MethodParameter parameter,Type type,Class<? extends HttpMessageConverter<?>> converter){return true;}
    @Override public HttpInputMessage beforeBodyRead(HttpInputMessage message,MethodParameter parameter,Type type,Class<? extends HttpMessageConverter<?>> converter)throws IOException{
        if(message.getHeaders().getContentLength()>MAX_BYTES)throw tooLarge();
        byte[] body=message.getBody().readNBytes(MAX_BYTES+1);
        if(body.length>MAX_BYTES)throw tooLarge();
        return new HttpInputMessage(){public HttpHeaders getHeaders(){return message.getHeaders();}public InputStream getBody(){return new ByteArrayInputStream(body);}};
    }
    private ResponseStatusException tooLarge(){return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"Request exceeds 512 KiB");}
}
