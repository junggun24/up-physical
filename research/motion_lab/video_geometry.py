"""Explicit decoder boundary: upright square-pixel RGB, many HWC resolutions.

This version does not silently autorotate or correct non-square sample pixels.
Those video formats must be converted explicitly before person tracking.
"""
from fractions import Fraction
import json
from pathlib import Path
import shutil
import subprocess

import av


def validate_geometry_metadata(width,height,sample_aspect_ratio,rotations):
    if type(width) is not int or type(height) is not int or not 16<=width<=4096 or not 16<=height<=4096:
        raise ValueError('native upright RGB dimensions must each be16..4096')
    unspecified=sample_aspect_ratio in (None,'N/A','0:1','0/1','')
    try:sar=Fraction(1) if unspecified else Fraction(str(sample_aspect_ratio).replace(':','/'))
    except (ValueError,ZeroDivisionError) as exc:raise ValueError('invalid video sample aspect ratio') from exc
    if sar!=1:raise ValueError('non-square sample pixels unsupported; convert to square-pixel upright RGB first')
    if any(abs(float(angle)%360)>1e-6 and abs(float(angle)%360-360)>1e-6 for angle in rotations):
        raise ValueError('rotation metadata unsupported; convert to upright RGB first')
    return {'native_size':[width,height],'sample_aspect_ratio':str(sar),
        'sample_aspect_ratio_unspecified_assumed_square':unspecified,'rotation_metadata_degrees':list(map(float,rotations)),
        'upright_square_pixel_supported':True,'automatic_rotation_or_SAR_correction':False,
        'supported_scope':'upright square-pixel native HWC dimensions16..4096, not arbitrary orientation formats'}


def inspect_video_geometry(path):
    path=Path(path).resolve(strict=True);ffprobe=shutil.which('ffprobe')
    if ffprobe:
        command=[ffprobe,'-v','error','-select_streams','v:0','-show_entries',
            'stream=width,height,sample_aspect_ratio:stream_tags=rotate:stream_side_data=rotation','-of','json',str(path)]
        value=json.loads(subprocess.run(command,check=True,capture_output=True,text=True).stdout)
        streams=value.get('streams',[])
        if len(streams)!=1:raise ValueError('one selected video stream required')
        s=streams[0];rotations=[]
        if 'rotate' in s.get('tags',{}):rotations.append(float(s['tags']['rotate']))
        rotations.extend(float(d['rotation']) for d in s.get('side_data_list',[]) if 'rotation' in d)
        result=validate_geometry_metadata(int(s['width']),int(s['height']),s.get('sample_aspect_ratio'),rotations)
        result['metadata_reader']='ffprobe_stream_tags_and_display_matrix_rotation'
    else:
        with av.open(str(path)) as video:
            s=video.streams.video[0];first=next(video.decode(video=0))
            if any('DISPLAYMATRIX' in str(item.type).upper() for item in first.side_data):
                raise ValueError('display-matrix orientation requires ffprobe validation or explicit upright conversion')
            rotations=[float(s.metadata['rotate'])] if 'rotate' in s.metadata else []
            result=validate_geometry_metadata(s.width,s.height,str(s.sample_aspect_ratio) if s.sample_aspect_ratio else None,rotations)
            result['metadata_reader']='PyAV_metadata_no_display_matrix'
    result['source_video']=str(path)
    return result
