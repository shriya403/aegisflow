export interface Identity {tenant:string;user:string;username:string;role:string;demo:boolean}
export const handlers=['START','TRANSFORM','VALIDATION','DECISION','DELAY','PARALLEL','JOIN','APPROVAL','COMPENSATION','END','FLAKY'] as const
export type Handler=typeof handlers[number]
export interface TaskNode {id:string;type:Handler;durationMs?:number;priority?:number;maxAttempts?:number;timeoutMs?:number;cpu?:number;memoryMb?:number;decision?:boolean;x?:number;y?:number}
export interface EdgeSpec {from:string;to:string;when?:boolean|null}
export interface Definition {name:string;nodes:TaskNode[];edges:EdgeSpec[]}
export interface Analysis {order:string[];layers:string[][];remainingMs:Record<string,number>;criticalPath:string[];estimatedMs:number}
export interface Workflow {id:string;name:string;version:number}
export interface Version extends Workflow {definition:Definition;analysis:Analysis}
export interface Run extends Workflow {status:string;workflow_id:string;started_at:string|null;ended_at:string|null;created_at:string}
export interface Task {node_id:string;type:string;status:string;attempt:number;max_attempts:number;duration_ms:number;priority:number;worker_id:string|null;started_at:string|null;ended_at:string|null;input?:number[];output:Record<string,unknown>|null;lease_until:string|null}
export interface Attempt {node_id:string;attempt:number;worker_id:string;started_at:string;ended_at:string|null;outcome:string|null;trace_id?:string|null}
export interface EventRow {id:number;run_id:string;node_id:string|null;kind:string;detail:string;created_at:string}
export interface Detail extends Run {tasks:Task[];events:EventRow[];attempts:Attempt[];definition:Definition;analysis:Analysis}
export interface Worker {id:string;online:boolean;heartbeat:string;slots:number;cpu:number;memory_mb:number;active:number;completed:number;capabilities:string;draining:boolean}
export interface Metrics {executions:number;active:number;failed:number;succeeded:number;avg_duration_ms:number|null;queue:number;running:number;retries:number;attempts:number;p95_ms:number|null;workers:number;slots:number;states:{status:string;total:number}[];timeline:{bucket:string;total:number}[]}
export interface Audit {id:number;actor:string;action:string;subject:string;created_at:string}
export interface Config {seed:number;profile:string;tasks:number;workers:number;slotsPerWorker:number;cpuPerWorker:number;memoryPerWorkerMb:number;durationScale:number;priorityRange:number}
export interface Simulation {policy:string;makespanMs:number;averageCompletionMs:number;p95WaitMs:number;throughputPerSecond:number;utilization:number;fairness:number;retryRate:number;deadlineViolations:number;timeline:{task:string;worker:number;startMs:number;endMs:number;decision:string;tenant:string}[]}
export async function api<T>(path:string,method='GET',body?:unknown,headers?:Record<string,string>):Promise<T>{
 const res=await fetch('/api/v1'+path,{method,credentials:'same-origin',headers:{...(method!=='GET'?{'Content-Type':'application/json'}:{}),...headers},body:method==='GET'?undefined:JSON.stringify(body??{})})
 const txt=await res.text();let data:unknown;try{data=txt?JSON.parse(txt):undefined}catch{throw new Error('The control plane returned an unreadable response')}
 if(!res.ok){if(res.status===401)window.dispatchEvent(new Event('session-expired'));throw new Error((data as {error?:string})?.error||('Request failed ('+res.status+')'))}return data as T
}
export function fmtTime(value?:string|null){return value?new Date(value).toLocaleTimeString([],{hour:'2-digit',minute:'2-digit',second:'2-digit'}):'—'}
export function elapsed(ms?:number|null){if(ms===null||ms===undefined)return '—';return ms<1000?Math.round(ms)+' ms':(ms/1000).toFixed(1)+' s'}
export function human(v:string){return v.toLowerCase().replaceAll('_',' ').replace(/^./,x=>x.toUpperCase())}
export function navigate(path:string){location.hash=path}
export function layout(d:Definition):Record<string,{x:number;y:number}>{
 const depth=new Map<string,number>();const visiting=new Set<string>();const result:Record<string,{x:number;y:number}>={};
 function level(id:string):number{if(depth.has(id))return depth.get(id)!;if(visiting.has(id))return 0;visiting.add(id);const parents=d.edges.filter(e=>e.to===id).map(e=>e.from);const n=parents.length?1+Math.max(...parents.map(level)):0;visiting.delete(id);depth.set(id,n);return n}
 const columns=new Map<number,string[]>();for(const n of d.nodes){const l=level(n.id);columns.set(l,[...(columns.get(l)??[]),n.id])}
 for(const [l,ids]of columns)ids.forEach((id,i)=>{result[id]={x:l*185,y:(i-(ids.length-1)/2)*102}})
 return result
}
