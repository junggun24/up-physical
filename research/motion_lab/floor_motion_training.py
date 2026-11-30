"""Expanded one-phase driver; ownmodel/loss/optimizer helpers remain immutable.

This copies only the bounded optimization orchestration to support the new
12000step/900s source-phase protocol. It does not patch old module globals or
change old checkpoint/public pipeline behavior.
"""
from pathlib import Path
import json,time,hashlib
import torch
from .runtime import select_device,synchronize
from .tracked_motion_model import TrackedMotionModel
from .tracked_motion_data import BalancedWindowSampler,balanced_training_statistics,fit_planar_baseline
from .tracked_motion_training import (masked_training_loss,augment_training_inputs,save_training_checkpoint,
    select_validation_checkpoint,validation_input_coverage,_json_value,_code_hashes,CORE,LOSS_WEIGHTS,OPTIMIZER)


def experiment_code_hashes():
    hashes=_code_hashes()
    for name in ('floor_motion_data.py','floor_motion_training.py','floor_motion_evaluation.py',
                 'floor_motion_pipeline.py','person_tracking_floor.py','tracked_motion_pipeline.py','video_geometry.py'):
        hashes[name]=hashlib.sha256(Path(__file__).with_name(name).read_bytes()).hexdigest()
    for name in ('global_person_tracking.py','person_detection_yolox.py'):
        hashes[name]=hashlib.sha256(Path(__file__).with_name(name).read_bytes()).hexdigest()
    return hashes


def train_floor_model(train,validation,output_dir,*,device='cpu',steps=12000,max_seconds=900,seed=17,
                        resume_from=None):
    """One fresh bounded phase, no TEST argument or continuation."""
    from .floor_motion_evaluation import evaluate_floor_model as evaluate_tracked_model
    if (train.split!='train' or validation.split!='validation'
            or train.manifest_sha256!=validation.manifest_sha256
            or type(steps) is not int or not 1<=steps<=12000
            or type(max_seconds) not in (int,float) or not 0<max_seconds<=900
            or seed!=17 or resume_from is not None):raise ValueError('fresh single-phase expanded protocol capped at12000steps/900seconds required')
    input_preflight=validation_input_coverage(validation)
    if not input_preflight['passes_all_clips']:
        raise ValueError('VAL RGB tracking/context coverage below.9; fix the input frontend before spending the training budget: '+json.dumps(input_preflight))
    if train.frontend_freeze!=validation.frontend_freeze:raise ValueError('TRAIN and VAL frontend freezes differ')
    output=Path(output_dir);output.mkdir(parents=True,exist_ok=False)
    selected=select_device(device);code=experiment_code_hashes()
    torch.manual_seed(seed);generator=torch.Generator().manual_seed(seed)
    statistics=balanced_training_statistics(train.segments)
    planar=fit_planar_baseline(train.segments);statistics['planar_xy_matrix']=torch.tensor(planar.pop('xy_matrix'),dtype=torch.float64)
    statistics['planar_fit']=planar
    model=TrackedMotionModel(statistics['fixed_offsets_m']).to(selected)
    optimizer=torch.optim.Adam(model.parameters(),**OPTIMIZER);completed=0;history=[]
    initial_steps=completed;sampler=BalancedWindowSampler(train.segments,train.windows)
    (output/'train-statistics.json').write_text(json.dumps(_json_value(statistics),indent=2)+'\n')
    (output/'registry.json').write_text(json.dumps(train.registry,indent=2)+'\n')
    metadata={'supervised_manifest_path':str(train.manifest_path),'supervised_manifest_sha256':train.manifest_sha256,
        'code_sha256':code,'experiment':'floor_expanded_v1','fresh_single_phase':True,
        'frontend_freeze':train.frontend_freeze,'baseline_full_pipeline':train.baseline,
        'S8_sources_source_only_sealed_during_training':True,'S4_S5_prior_seen_now_TRAIN':True,'seed':seed,'batch_size':8,'window_size':9,'stride':4,
        'temporal_policy':'short_masked_missing_max3_hard_longloss_reacquire_source_time_reset_min5of9_currentmissingNULL',
        'loss_weights':LOSS_WEIGHTS,'optimizer':OPTIMIZER,'sampler':'equal_person_then_equal_usable_segment_then_equal_window',
        'loss_mask':'source_GT_valid_AND_current_RGB_frame_valid_with_eligible_context_no_GT_tracking_filter',
        'augmentation':{'brightness':[-.1,.1],'contrast':[.8,1.2],'channel_gain':[.9,1.1],
                        'same_transform_all9frames':True,'IMAGE_xy_sigma_in_minus1_plus1':.02,'joint_dropout':.1,
                        'IMAGE_noise_and_joint_dropout_shared_across_time':True,'geometry_flip':False},
        'temporal_stochastic_policy_version':'channel_locked_Dropout1d_and_window_shared_IMAGE_noise_dropout_v2',
        'external_frontend':'MediaPipe IMAGE x/y/confidence only; no z/world3D teacher',
        'final_test_used_for_selection':False,'resume_from':str(resume_from) if resume_from else None}
    synchronize(selected);started=time.perf_counter();loss_history=[];finite_gradients=False;skipped_empty=0
    initial_validation=evaluate_tracked_model(model,validation,statistics,device=selected)
    print(json.dumps({'stage':'initial_validation','macro_mpjpe_m':initial_validation['macro_mpjpe_m'],
                      'coverage':initial_validation['macro_prediction_frame_coverage'],'feasible':initial_validation['feasible']}),flush=True)

    def validate_and_save():
        if experiment_code_hashes()!=code:raise ValueError('experiment source changed during optimization')
        report=evaluate_tracked_model(model,validation,statistics,device=selected)
        checkpoint=(output/f'step-{completed:07d}.pt').resolve()
        record={'step':completed,'macro_mpjpe_m':report['macro_mpjpe_m'],'feasible':report['feasible'],
                'macro_prediction_frame_coverage':report['macro_prediction_frame_coverage'],'checkpoint':str(checkpoint),
                'validation':report}
        history.append(record)
        save_training_checkpoint(checkpoint,model,optimizer,generator,step=completed,
            metadata={**metadata,'validation_records':history},statistics=statistics)
        (output/f'validation-{completed:07d}.json').write_text(json.dumps(report,indent=2,allow_nan=False)+'\n')
        print(json.dumps({'stage':'validation','step':completed,'macro_mpjpe_m':report['macro_mpjpe_m'],
            'coverage':report['macro_prediction_frame_coverage'],'feasible':report['feasible'],
            'elapsed_seconds':time.perf_counter()-started}),flush=True)
        return record

    while (completed-initial_steps<steps and time.perf_counter()-started<max_seconds
           and not (output/'STOP_REQUESTED').exists()):
        indices=sampler.draw(8,generator);inputs,labels=train.batch(indices,device='cpu')
        inputs=augment_training_inputs(inputs,generator)
        loss_mask=labels['target_mask']&inputs['frame_valid'][...,None]
        if not loss_mask[:,:,CORE].any():skipped_empty+=1;continue
        inputs={k:v.to(selected) for k,v in inputs.items()};target=labels['target'].to(selected);loss_mask=loss_mask.to(selected)
        model.train();optimizer.zero_grad();prediction=model(**inputs)
        losses=masked_training_loss(prediction,target,loss_mask,inputs['relative_dt'])
        loss=losses['total']
        if not torch.isfinite(loss).item():raise RuntimeError('nonfinite own3D training objective')
        loss.backward();grads=[p.grad for p in model.parameters() if p.grad is not None]
        if not grads:raise RuntimeError('missing own3D gradients')
        # One aggregate norm catches nonfinite gradients without a per-parameter
        # GPU synchronization; the same norm performs the preregistered clipping.
        norm=torch.nn.utils.clip_grad_norm_(model.parameters(),5.,error_if_nonfinite=True)
        finite_gradients|=bool(norm.item()>0)
        optimizer.step();completed+=1
        if completed==initial_steps+1 or completed%100==0:
            point={'step':completed,'loss':float(loss.item()),'elapsed_seconds':time.perf_counter()-started}
            loss_history.append(point);print(json.dumps({'stage':'training',**point}),flush=True)
        if completed%1000==0:validate_and_save()
    if not history or history[-1]['step']!=completed:latest=validate_and_save()
    else:latest=history[-1]
    synchronize(selected);elapsed=time.perf_counter()-started
    chosen=select_validation_checkpoint(history)
    previous=history[-2] if len(history)>=2 else None
    improvement=((previous['macro_mpjpe_m']-latest['macro_mpjpe_m'])/previous['macro_mpjpe_m']
                 if previous is not None and previous['macro_mpjpe_m']>0 else None)
    continuation_eligible=False # Explicit single-phase user/root budget; no automatic extension.
    report={'schema_version':'motion-lab-floor-expanded-training-report-v1','device':str(selected),
        'requested_additional_steps':steps,'initial_steps':initial_steps,'completed_steps':completed,
        'completed_additional_steps':completed-initial_steps,'elapsed_seconds_including_regular_validation':elapsed,
        'max_seconds':max_seconds,'status':('interrupted_safe_step_boundary' if (output/'STOP_REQUESTED').exists()
                                          else 'completed' if completed-initial_steps==steps else 'time_limit'),
        'parameter_count':sum(p.numel() for p in model.parameters()),'initial_validation':initial_validation,
        'validation_records':history,'selected':chosen,'latest_checkpoint':latest['checkpoint'],
        'selection_rule':'best_macro_FK_error_among_feasible_VAL_checkpoints_else_lowest_diagnostic_only',
        'continuation_eligible':bool(continuation_eligible),'last_two_validation_relative_improvement':improvement,
        'extension_allowed':False,'step0_validation_scope':'monitor_only_trained_checkpoint_selection_at1000andend','skipped_batches_with_no_available_observed_GT':skipped_empty,
        'finite_nonzero_gradients_observed':finite_gradients,'loss_history':loss_history,
        'metadata':metadata,'source_only_input_preflight':input_preflight,
        'source_only_TRAIN_tracking_context_counts':validation_input_coverage(train),
        'train_native_frames':sum(len(s['source_frame_indices']) for s in train.segments),
        'validation_native_frames':sum(len(s['source_frame_indices']) for s in validation.segments),
        'lazy_rgb_uint8_cache_bytes':train.rgb_cache_bytes,'train_window_count':len(train),
        'torch_version':str(torch.__version__),'final_test_evaluated':False,'commercial_use_allowed':False}
    (output/'report.json').write_text(json.dumps(_json_value(report),indent=2,allow_nan=False)+'\n')
    return report
