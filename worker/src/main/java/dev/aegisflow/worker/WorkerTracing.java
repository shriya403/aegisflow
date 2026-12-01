package dev.aegisflow.worker;

import io.opentelemetry.api.common.*;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Context;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.*;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.util.Map;

final class WorkerTracing implements AutoCloseable {
    private final OpenTelemetrySdk sdk;
    WorkerTracing(String id){
        var resources=Resource.getDefault().merge(Resource.create(Attributes.of(AttributeKey.stringKey("service.name"),"aegisflow-worker",AttributeKey.stringKey("service.instance.id"),id)));
        var provider=SdkTracerProvider.builder().setResource(resources).setSampler(Sampler.parentBased(Sampler.alwaysOff()));
        String endpoint=System.getenv("OTLP_ENDPOINT");
        if(endpoint!=null&&!endpoint.isBlank())provider.addSpanProcessor(BatchSpanProcessor.builder(OtlpHttpSpanExporter.builder().setEndpoint(endpoint).build()).build());
        sdk=OpenTelemetrySdk.builder().setTracerProvider(provider.build()).build();
    }
    Span start(Map<String,Object> claim){
        var builder=sdk.getTracer("dev.aegisflow.worker").spanBuilder("handle "+claim.get("type")).setSpanKind(SpanKind.CONSUMER)
                .setAttribute("aegis.run",claim.get("run").toString()).setAttribute("aegis.node",claim.get("node").toString());
        if(claim.get("traceparent") instanceof String header){
            String[] parts=header.split("-");
            if(parts.length==4){
                var parent=SpanContext.createFromRemoteParent(parts[1],parts[2],parts[3].equals("01")?TraceFlags.getSampled():TraceFlags.getDefault(),TraceState.getDefault());
                if(parent.isValid())builder.setParent(Context.root().with(Span.wrap(parent)));
            }
        }
        return builder.startSpan();
    }
    @Override public void close(){sdk.close();}
}
