from pathlib import Path
from concurrent.futures import ThreadPoolExecutor,as_completed
import json,time,requests,pandas as pd,numpy as np,hashlib,gzip
R=Path(__file__).resolve().parent;D=R/'data';D.mkdir(exist_ok=True)
j=json.loads((R/'production_snapshot.json').read_text());start=j['fills'][0]['fill_time_millis']//60000*60000;end=j['cutoff_ms']//60000*60000
old=pd.read_csv(R.parent/'contract_spacing_6m_20261028/bars.csv');old=old[old.timestamp_ms>=start];lo=int(old.timestamp_ms.iloc[-1])+60000

def get(path,params):
 for i in range(4):
  try:
   r=requests.get('https://api.bybit.com'+path,params=params,timeout=25);r.raise_for_status();x=r.json();assert x['retCode']==0,x;return x['result']['list']
  except Exception:
   if i==3:raise
   time.sleep(i+1)
def chunk(job):
 label,a,z=job;p='/v5/market/kline' if label=='linear' else '/v5/market/mark-price-kline';raw=get(p,dict(category='linear',symbol='BTCUSDT',interval=1,start=a,end=z-1,limit=1000))
 b=pd.DataFrame([x[:5] for x in raw],columns=['timestamp_ms']+[label+'_'+c for c in ['open','high','low','close']]).apply(pd.to_numeric);assert len(b)==(z-a)//60000
 return label,b
parts={'linear':[],'mark':[]};jobs=[(l,a,min(a+60000000,end)) for l in parts for a in range(lo,end,60000000)]
with ThreadPoolExecutor(max_workers=4) as pool:
 for f in as_completed([pool.submit(chunk,job) for job in jobs]):
  l,b=f.result();parts[l].append(b)
x=pd.concat(parts['linear']).merge(pd.concat(parts['mark']),on='timestamp_ms',validate='one_to_one');cols=['timestamp_ms']+[l+'_'+c for l in parts for c in ['open','high','low','close']]
b=pd.concat([old[cols],x[cols]]).sort_values('timestamp_ms').reset_index(drop=True);assert np.array_equal(b.timestamp_ms,np.arange(start,end,60000))
b.columns=['timestamp_ms','open','high','low','close','mark_open','mark_high','mark_low','mark_close'];b.to_csv(D/'bars.csv.gz',index=False)
raw=get('/v5/market/funding/history',dict(category='linear',symbol='BTCUSDT',startTime=start,endTime=end-1,limit=200));f=pd.DataFrame([dict(timestamp_ms=int(x['fundingRateTimestamp']),rate=float(x['fundingRate'])) for x in raw]).sort_values('timestamp_ms');assert len(f)==72;assert (np.diff(f.timestamp_ms)==28800000).all();f.to_csv(D/'funding.csv',index=False)
manifest=dict(start_ms=start,end_exclusive_ms=end,cycle_start_ms=j['fills'][0]['fill_time_millis'],snapshot_cutoff_ms=j['cutoff_ms'],rows=len(b),funding_rows=len(f),source='Bybit V5 BTCUSDT perpetual last/mark 1m OHLC and funding history; immutable prior archive plus fresh public extension',sha256={p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in D.iterdir() if p.is_file()})
(D/'manifest.json').write_text(json.dumps(manifest,indent=2));print(manifest,flush=True)
