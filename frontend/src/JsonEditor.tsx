import {Editor,loader} from '@monaco-editor/react'
import * as monaco from 'monaco-editor/esm/vs/editor/editor.api.js'
import EditorWorker from 'monaco-editor/esm/vs/editor/editor.worker.js?worker'
import 'monaco-editor/esm/vs/language/json/monaco.contribution.js'
import JsonWorker from 'monaco-editor/esm/vs/language/json/json.worker.js?worker'
self.MonacoEnvironment={getWorker:(_,label)=>label==='json'?new JsonWorker():new EditorWorker()}
loader.config({monaco})
export default function JsonEditor({text,change}:{text:string;change:(s:string)=>void}){return <Editor height="310px" value={text} language="json" theme={document.documentElement.dataset.theme==='light'?'vs-light':'vs-dark'} onChange={s=>change(s||'')} options={{minimap:{enabled:false},fontSize:13,automaticLayout:true,scrollBeyondLastLine:false}}/>}
