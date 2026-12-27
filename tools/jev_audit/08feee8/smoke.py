"""Run from project root with Python 3.10+ and ml/requirements.txt. No network or live data."""
import sys
sys.path.insert(0, "ml")
from pathlib import Path
Path("build/review").mkdir(parents=True, exist_ok=True)
import json,torch,tempfile,argparse
import train_jev_v9_temporal as tr
import train_tiny_cnn_v5 as v5
torch.set_num_threads(1)
print(torch.__version__)
with tempfile.TemporaryDirectory(dir='build/review') as dirname:
    p=Path(dirname)
    data=p/'rl.jsonl'
    rows=[]
    for e in range(4):
        for t in range(8):
            def state(i):
                z=[0.]*64;z[20]=1.;z[17]=.7;z[2]=i/10.;return z
            rows.append(dict(session=str(e),specialist='nav',s=state(t),s2=state(t+1),rx=t/10.,ly=-1.,lx=0.,r=(t-3.)/10.,m=t,mask=0,ts=t*100+1,ts2=t*100+101,terminated=t==7,truncated=False))
    data.write_text(''.join(json.dumps(r)+'\n' for r in rows))
    params={}
    for enc,algo in [('gru','iql'),('gru','awr'),('tcn','cql'),('mlp','bc')]:
        folder=p/(enc+'_'+algo)
        args=argparse.Namespace(dataset=data,encoder=enc,algo=algo,out_dir=folder,seed=42,hidden_dim=32,batch_size=8,seq_len=8,epochs=1,lr=3e-4)
        tr.train(args)
        params[algo]=torch.load(folder/f'jev_v9_{enc}_{algo}.pt',weights_only=False,map_location='cpu')['state_dict']
    print('IQL vs AWR',len(params['iql']),max((v-params['awr'][k]).abs().max().item() for k,v in params['iql'].items()))
    manifest=p/'empty.jsonl';manifest.write_text('')
    sys.argv=['v5','--manifest',str(manifest),'--out-dir',str(p/'v5')]
    v5.main()
    print('v5 outputs:',list((p/'v5').glob('*')))

from data_validator import validate_and_slice
with tempfile.TemporaryDirectory(dir='build/review') as dirname:
    d=Path(dirname)
    record=dict(s=[0.]*64,s2=[0.]*64,session='s',specialist='a',r=0,rx=0,ly=0,lx=0,m=0,ts=1,ts2=2)
    bad=[record,dict(record,s=[1.]*64,ts=2,ts2=3),dict(record,ts=3,ts2=4,lx=float('nan')),dict(record,ts=4,ts2=5,m=36,ly=8,s=[0],s2=[1])]
    def check(rows):
        (d/'probe.jsonl').write_text(''.join(json.dumps(r)+'\n' for r in rows))
        print(validate_and_slice(d/'probe.jsonl',d/'clean.jsonl'))
    check(bad)
    try: check([dict(record,ts="bad")])
    except Exception as ex: print('bad timestamp:',repr(ex))
