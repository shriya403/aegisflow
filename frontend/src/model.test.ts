import {describe,expect,it} from 'vitest'
import {elapsed,layout,human,type Definition} from './model'
describe('workflow canvas',()=>{
 const diamond:Definition={name:'Fan-in',nodes:['source','a','b','join'].map(id=>({id,type:'DELAY'})),edges:[{from:'source',to:'a'},{from:'source',to:'b'},{from:'a',to:'join'},{from:'b',to:'join'}]}
 it('puts parallel tasks in the same column and their join to the right',()=>{const p=layout(diamond);expect(p.a.x).toBe(p.b.x);expect(p.a.y).not.toBe(p.b.y);expect(p.join.x).toBeGreaterThan(p.a.x)})
 it('lays out disconnected roots',()=>{const p=layout({...diamond,edges:[]});expect(p.source.x).toBe(p.join.x);expect(p.a.y).not.toBe(p.b.y)})
 it('formats missing measurements and backend statuses',()=>{expect(elapsed(null)).toBe('—');expect(elapsed(0)).toBe('0 ms');expect(elapsed(1500)).toBe('1.5 s');expect(human('RETRY_WAIT')).toBe('Retry wait')})
})
