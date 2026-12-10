#!/usr/bin/env python3
"""检验自检本身：往样例设计包里逐一注入错误，确认 selfcheck.py 每一种都能查出来。

用法：python3 mutate.py <types 目录> <样例集.md>
"""
import copy
import json
import os
import subprocess
import sys
import tempfile
from collections import OrderedDict

HERE = os.path.dirname(os.path.abspath(__file__))
sys.dont_write_bytecode = True  # 不在仓库里留下 __pycache__
sys.path.insert(0, HERE)
import convert  # noqa: E402

TYPES_DIR, MD = sys.argv[1], sys.argv[2]
B = os.path.join(TYPES_DIR, 'builtin.json')
S = os.path.join(TYPES_DIR, 'samples.json')
G = os.path.join(TYPES_DIR, 'goal.json')
TMP = os.path.join(tempfile.mkdtemp(), 'm.json')
base = json.load(open(S, encoding='utf-8'), object_pairs_hook=OrderedDict)


def T(d,name): return next(t for t in d['types'] if t['identifier'].endswith(name))
def F(t,fid): return next(f for f in t['fields'] if f['identifier']==fid)
def write(d,path=TMP,canon=True):
    if canon:
        d=OrderedDict(d); d['types']=[convert.canon_type(dict(t)) for t in d['types']]
    open(path,'w',encoding='utf-8').write(json.dumps(d,ensure_ascii=False,indent=2)+'\n')
def run(expect, mut, canon=True):
    d=copy.deepcopy(base); mut(d); write(d,canon=canon)
    r=subprocess.run([sys.executable,os.path.join(HERE,'selfcheck.py'),B,TMP,G,'--md',MD],capture_output=True,text=True)
    hit=[l for l in r.stdout.splitlines() if l.startswith(expect)]
    print(('抓到 ' if hit else '漏了 ')+expect.ljust(5), '|', (hit[0] if hit else r.stdout.strip().splitlines()[-1])[:110])
    return bool(hit)
cases=[
 ('S1', lambda d: T(d,'milestone').__setitem__('sentence','里程碑{milestone_name}，于{due}到期[，成本{cost}万元 | ，成本未定]。')),
 ('S1', lambda d: T(d,'milestone').__setitem__('sentence','里程碑{milestone_name}，于{due}到期，成本{cost}万元，包括任务{tasks}。')),
 ('S1', lambda d: T(d,'person').__setitem__('sentence', T(d,'person')['sentence'].replace('[，身高{height}米 | ，身高不详]','').replace('[，{age}岁 | ，年龄不详]','[，{age}岁，身高{height}米 | ，不详]'))),
 ('S9', lambda d: F(T(d,'team'),'leader').__setitem__('ref_target','team_name')),
 ('S9', lambda d: F(T(d,'appraisal'),'best_project').__setitem__('ref_target','$nope')),
 ('S7', lambda d: F(T(d,'milestone'),'tasks')['arguments'].pop()),
 ('S7', lambda d: F(T(d,'project'),'milestones')['arguments'].__setitem__(1, {'param':'deadline','value':'{team.members}'})),
 ('S7', lambda d: F(T(d,'portfolio'),'projects')['arguments'].__setitem__(2, {'param':'currency','value':'{"人民币"}'})),
 ('S7', lambda d: F(T(d,'project'),'milestones')['arguments'].__setitem__(0, {'param':'people','value':'{team.leader}'})),
 ('S10', lambda d: F(T(d,'milestone'),'tasks')['arguments'].__setitem__(0, {'param':'candidates','value':'{$people}'}) or T(d,'milestone')['params'][0].__setitem__('quantity','列表') or F(T(d,'project'),'milestones')['arguments'].__setitem__(0, {'param':'people','value':'{$allowed_tags}'})),
 ('S11', lambda d: F(T(d,'milestone'),'due')['field_checks'][0].__setitem__('content','{due} 不高于 {$nope}')),
 ('S11', lambda d: F(T(d,'schedule'),'end_at')['field_checks'].append({'scope':'本身','form':'表达式','content':'{end_at} 不高于 {follow_up}'})),
 ('S11', lambda d: T(d,'project')['type_checks'].append({'scope':'本身','form':'表达式','content':'{team.members.name} 不为空'})),
 ('S11', lambda d: F(T(d,'metric'),'value_form')['field_checks'][0].__setitem__('content','{value_form.基础} 不等于 def/core/boolean')),
 ('S11', lambda d: T(d,'review')['type_checks'].append({'scope':'本身','form':'表达式','content':'{metric.value_form.nope} 为空'})),
 ('S15', lambda d: T(d,'task')['params'].append({'identifier':'spare','name':'备用','quantity':'可选','type':'def/core/text'})),
 ('S16', lambda d: F(T(d,'metric'),'current').__setitem__('type','{subject}')),
 ('S16', lambda d: F(T(d,'metric'),'current').__setitem__('type','{target}')),
 ('S19', lambda d: F(T(d,'person'),'name').__setitem__('type','def/core/type_ref')),
 ('S18', lambda d: T(d,'person')['type_checks'].append({'scope':'本身','form':'内置','content':'static_rules'})),
 ('S20', lambda d: T(d,'task')['params'][0].__setitem__('identifier','title')),
 ('S3', lambda d: F(T(d,'task'),'title').__setitem__('type','def/sample/param/milestone')),
 ('S5', lambda d: F(T(d,'person'),'name').pop('description')),
 ('S6', lambda d: F(T(d,'person'),'nicknames')['list_spec'].__setitem__('max_items',-1)),
 ('S6', lambda d: F(T(d,'person'),'nicknames')['list_spec'].__setitem__('max_items',0)),
 ('S19', lambda d: F(T(d,'metric'),'target').__setitem__('quantity','可选')),
 ('S16', lambda d: F(T(d,'review'),'metric').__setitem__('quantity','可选')),
 ('S1', lambda d: T(d,'person').__setitem__('sentence', T(d,'person')['sentence'].replace('{name}', '[{name} | 无名]', 1))),
 ('S19', lambda d: F(T(d,'person'),'name').__setitem__('type','def/core/check')),
 ('S19', lambda d: T(d,'milestone')['params'][1].__setitem__('type','def/core/value_type_def')),
 ('S20', lambda d: T(d,'milestone')['params'][1].__setitem__('name', T(d,'milestone')['params'][0]['name'])),
 ('原文', lambda d: T(d,'schedule')['fields'].pop() and T(d,'schedule').__setitem__('sentence', T(d,'schedule')['sentence'].replace('[，{follow_up}复盘 | ，不复盘]',''))),
 ('格式', lambda d: F(T(d,'person'),'age').__setitem__('quantity','一个')),
 ('格式', lambda d: F(T(d,'team'),'tags')['field_checks'][0].__setitem__('scope','本身')),
 ('格式', lambda d: F(T(d,'milestone'),'tasks')['arguments'][0].__setitem__('param','$candidates')),
 ('类型引用', lambda d: F(T(d,'team'),'members').__setitem__('type','def/sample/basic/persn')),
 ('二、5', lambda d: F(T(d,'team'),'members').__setitem__('type','def/sample/basic/person@1')),
]
ok=all([run(e,m) for e,m in cases])
# 非规范写法：键顺序颠倒
def swap(d):
    t=T(d,'person'); items=list(t.items()); t.clear(); t.update(reversed(items))
ok = run('格式', swap, canon=False) and ok
print('全部注入错误都被抓到' if ok else '有漏检')
sys.exit(0 if ok else 1)
