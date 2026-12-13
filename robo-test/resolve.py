import subprocess, xml.etree.ElementTree as ET, pathlib, re, sys
NS={'m':'http://maven.apache.org/POM/4.0.0'}
REPOS=['https://repo1.maven.org/maven2','https://dl.google.com/dl/android/maven2']
CACHE=pathlib.Path.home()/'workspace/tools/android-build/m2cache'; CACHE.mkdir(parents=True,exist_ok=True)
def fetch(url,dest):
    if dest.exists() and dest.stat().st_size>0: return True
    dest.parent.mkdir(parents=True,exist_ok=True)
    r=subprocess.run(['curl','-sfL','-o',str(dest),url])
    return r.returncode==0 and dest.exists() and dest.stat().st_size>0
def artifact(g,a,v,ext='jar'):
    path=g.replace('.','/')+'/'+a+'/'+v+'/'+f'{a}-{v}.{ext}'
    dest=CACHE/path
    for repo in REPOS:
        if fetch(repo+'/'+path,dest): return dest
    return None
seen={}; jars=[]
def resolve(g,a,v,depth=0):
    key=(g,a)
    if key in seen: return
    seen[key]=v
    pom=artifact(g,a,v,'pom')
    if not pom: print('NO POM',g,a,v); return
    jar=artifact(g,a,v,'jar')
    if jar: jars.append(str(jar))
    else: print('NO JAR',g,a,v)
    try: root=ET.parse(pom).getroot()
    except Exception as e: print('parse',g,a,e); return
    props={}
    pel=root.find('m:properties',NS)
    if pel is not None:
        for c in pel: props[c.tag.split('}')[1]]=c.text or ''
    props.update({'project.version':v,'pom.version':v,'project.groupId':g})
    # parent props (one level, best effort)
    parent=root.find('m:parent',NS)
    dm={}
    def collect_dm(r):
        d=r.find('m:dependencyManagement/m:dependencies',NS)
        if d is not None:
            for dep in d.findall('m:dependency',NS):
                gg=dep.findtext('m:groupId',None,NS); aa=dep.findtext('m:artifactId',None,NS); vv=dep.findtext('m:version',None,NS)
                if gg and aa and vv: dm[(gg,aa)]=vv
    collect_dm(root)
    if parent is not None:
        pg=parent.findtext('m:groupId',None,NS); pa=parent.findtext('m:artifactId',None,NS); pv=parent.findtext('m:version',None,NS)
        pp=artifact(pg,pa,pv,'pom')
        if pp:
            try:
                proot=ET.parse(pp).getroot(); collect_dm(proot)
                pel=proot.find('m:properties',NS)
                if pel is not None:
                    for c in pel: props.setdefault(c.tag.split('}')[1],c.text or '')
            except Exception: pass
    def sub(s):
        if not s: return s
        for _ in range(5):
            m=re.search(r'\$\{([^}]+)\}',s)
            if not m: break
            s=s.replace(m.group(0),props.get(m.group(1),''))
        return s
    deps=root.find('m:dependencies',NS)
    if deps is None: return
    for dep in deps.findall('m:dependency',NS):
        scope=dep.findtext('m:scope','compile',NS)
        if scope in ('test','provided','system','import'): continue
        if dep.findtext('m:optional','false',NS)=='true': continue
        gg=sub(dep.findtext('m:groupId',None,NS)); aa=sub(dep.findtext('m:artifactId',None,NS))
        vv=sub(dep.findtext('m:version',None,NS)) or sub(dm.get((gg,aa),''))
        if not gg or not aa or not vv or '[' in vv or '$' in vv: 
            print('skip dep',gg,aa,vv); continue
        resolve(gg,aa,vv,depth+1)
resolve('junit','junit','4.13.2')
resolve('org.robolectric','robolectric','4.14.1')
pathlib.Path('/home/hatch/workspace/youtube-brave-app/robo-test/classpath.txt').write_text(':'.join(jars))
print('jars',len(jars))
